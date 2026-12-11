package com.schwab.waitlist;

import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CourseOfferingServiceTest {

    @Test
    void enrollsWithinCapacityQueuesWhenFullAndPromotesFifo() {
        Set<String> eligible = eligibleSet("A", "B", "C", "D", "E");
        CourseOfferingService service = new CourseOfferingService(2, eligible::contains);

        assertEquals(EnrollmentResult.INELIGIBLE, service.enroll("X"));
        assertEquals(EnrollmentResult.ENROLLED, service.enroll("A"));
        assertEquals(EnrollmentResult.ALREADY_ENROLLED, service.enroll("A"));
        assertEquals(EnrollmentResult.ENROLLED, service.enroll("B"));

        assertEquals(EnrollmentResult.WAITLISTED, service.enroll("C"));
        assertEquals(EnrollmentResult.WAITLISTED, service.enroll("D"));
        assertEquals(EnrollmentResult.WAITLISTED, service.enroll("E"));
        assertEquals(EnrollmentResult.ALREADY_WAITLISTED, service.enroll("D"));

        // Dropping a waitlisted or unknown learner does not mutate state
        assertEquals(DropResult.Rejected.NOT_ENROLLED, service.drop("D"));
        assertEquals(DropResult.Rejected.NOT_ENROLLED, service.drop("X"));
        assertState(service, Set.of("A", "B"), "C", "D", "E");

        // Dropping enrolled learner promotes earliest waitlisted learner (C)
        assertEquals(dropped("C"), service.drop("A"));
        assertEquals(DropResult.Rejected.NOT_ENROLLED, service.drop("A"));

        // Re-enrolling A places A at the tail of the waitlist
        assertEquals(EnrollmentResult.WAITLISTED, service.enroll("A"));
        assertEquals(dropped("D"), service.drop("B"));
        assertState(service, Set.of("C", "D"), "E", "A");
    }

    @Test
    void skipsAndEvictsWaitlistedLearnersWhoLostEligibilityBeforePromotion() {
        Set<String> eligible = eligibleSet("A", "B", "C", "D");
        CourseOfferingService service = new CourseOfferingService(1, eligible::contains);

        for (String id : List.of("A", "B", "C", "D")) {
            service.enroll(id);
        }

        eligible.remove("B");
        eligible.remove("C");
        assertEquals(EnrollmentResult.ALREADY_WAITLISTED, service.enroll("B"));

        // A drops: B and C are skipped and evicted in order; D is promoted
        assertEquals(new DropResult.Dropped(Optional.of("D"), List.of("B", "C")), service.drop("A"));
        assertState(service, Set.of("D"));

        // Evicted B cannot re-enroll while still ineligible, but joins tail once eligible again
        assertEquals(EnrollmentResult.INELIGIBLE, service.enroll("B"));
        eligible.add("B");
        assertEquals(EnrollmentResult.WAITLISTED, service.enroll("B"));

        // If all waitlisted learners lose eligibility, seat opens cleanly with empty waitlist
        eligible.remove("B");
        assertEquals(new DropResult.Dropped(Optional.empty(), List.of("B")), service.drop("D"));
        assertState(service, Set.of());

        // Enrolled learner whose prerequisite is later revoked remains enrolled until dropping
        assertEquals(EnrollmentResult.ENROLLED, service.enroll("A"));
        eligible.remove("A");
        assertEquals(EnrollmentResult.ALREADY_ENROLLED, service.enroll("A"));
        assertEquals(dropped(null), service.drop("A"));
        assertState(service, Set.of());
    }

    @Test
    void restoringEligibilityBeforePromotionScanPreservesOriginalQueuePosition() {
        Set<String> eligible = eligibleSet("A", "B", "C");
        CourseOfferingService service = new CourseOfferingService(1, eligible::contains);

        service.enroll("A");
        service.enroll("B");
        service.enroll("C");

        eligible.remove("B");
        eligible.add("B");

        assertEquals(dropped("B"), service.drop("A"));
        assertState(service, Set.of("B"), "C");
    }

    @Test
    void invalidRequestsReturnClearResultsWithoutMutatingStateOrCallingPolicy() {
        assertThrows(IllegalArgumentException.class, () -> new CourseOfferingService(0, id -> true));
        assertThrows(IllegalArgumentException.class, () -> new CourseOfferingService(-5, id -> true));
        assertThrows(NullPointerException.class, () -> new CourseOfferingService(1, null));

        AtomicInteger policyChecks = new AtomicInteger();
        CourseOfferingService service = new CourseOfferingService(1, id -> {
            policyChecks.incrementAndGet();
            return true;
        });

        service.enroll("A");
        service.enroll("B");
        int baselineChecks = policyChecks.get();

        for (String badId : Arrays.asList(null, "", "   ", " A", "A ", "\tB")) {
            assertEquals(EnrollmentResult.INVALID_LEARNER_ID, service.enroll(badId));
            assertEquals(DropResult.Rejected.INVALID_LEARNER_ID, service.drop(badId));
        }

        assertEquals(baselineChecks, policyChecks.get());
        assertState(service, Set.of("A"), "B");
    }

    @Test
    void policyExceptionDuringDropLeavesEnrollmentAndWaitlistUnchanged() {
        Set<String> eligible = eligibleSet("A", "B", "C");
        AtomicBoolean failLookup = new AtomicBoolean(false);
        CourseOfferingService service = new CourseOfferingService(1, id -> {
            if (failLookup.get() && "C".equals(id)) {
                throw new IllegalStateException("Prerequisite service unavailable");
            }
            return eligible.contains(id);
        });

        service.enroll("A");
        service.enroll("B");
        service.enroll("C");

        // B will be marked for eviction, then C's check throws; neither A nor B should be removed
        eligible.remove("B");
        failLookup.set(true);

        assertThrows(IllegalStateException.class, () -> service.drop("A"));
        assertState(service, Set.of("A"), "B", "C");
    }

    @Test
    void snapshotReturnsImmutablePointInTimeCopy() {
        Set<String> eligible = eligibleSet("A", "B");
        CourseOfferingService service = new CourseOfferingService(1, eligible::contains);
        service.enroll("A");
        service.enroll("B");

        CourseOfferingService.OfferingSnapshot beforeDrop = service.snapshot();
        service.drop("A");

        assertEquals(Set.of("A"), beforeDrop.enrolled());
        assertEquals(List.of("B"), beforeDrop.waitlist());
        assertEquals(0, beforeDrop.availableSeats());
        assertThrows(UnsupportedOperationException.class, () -> beforeDrop.enrolled().clear());
        assertThrows(UnsupportedOperationException.class, () -> beforeDrop.waitlist().clear());
    }

    @RepeatedTest(20)
    void concurrentLastSeatContentionEnrollsExactlyOneAndWaitlistsOther() throws Exception {
        Set<String> eligible = eligibleSet("A", "B");
        CourseOfferingService service = new CourseOfferingService(1, eligible::contains);

        List<EnrollmentResult> results = runConcurrently(2, List.of(
                () -> service.enroll("A"),
                () -> service.enroll("B")
        ));

        boolean aWon = results.get(0) == EnrollmentResult.ENROLLED;
        assertEquals(
                aWon ? List.of(EnrollmentResult.ENROLLED, EnrollmentResult.WAITLISTED)
                     : List.of(EnrollmentResult.WAITLISTED, EnrollmentResult.ENROLLED),
                results
        );
        assertState(service, Set.of(aWon ? "A" : "B"), aWon ? "B" : "A");
    }

    @RepeatedTest(20)
    void concurrentDuplicateEnrollAndDropRequestsRemainIdempotent() throws Exception {
        Set<String> eligible = eligibleSet("A", "B", "C");
        CourseOfferingService service = new CourseOfferingService(1, eligible::contains);

        List<EnrollmentResult> enrollA = runConcurrently(2, Collections.nCopies(2, () -> service.enroll("A")));
        assertEquals(Set.of(EnrollmentResult.ENROLLED, EnrollmentResult.ALREADY_ENROLLED), new HashSet<>(enrollA));

        List<EnrollmentResult> enrollB = runConcurrently(2, Collections.nCopies(2, () -> service.enroll("B")));
        assertEquals(Set.of(EnrollmentResult.WAITLISTED, EnrollmentResult.ALREADY_WAITLISTED), new HashSet<>(enrollB));

        service.enroll("C");

        List<DropResult> dropA = runConcurrently(2, Collections.nCopies(2, () -> service.drop("A")));
        assertEquals(Set.of(dropped("B"), DropResult.Rejected.NOT_ENROLLED), new HashSet<>(dropA));
        assertState(service, Set.of("B"), "C");
    }

    @RepeatedTest(20)
    void concurrentDropVersusNewcomerAlwaysPromotesWaitlistedLearnerFirst() throws Exception {
        Set<String> eligible = eligibleSet("A", "B", "C");
        CourseOfferingService service = new CourseOfferingService(1, eligible::contains);
        service.enroll("A");
        service.enroll("B");

        List<Object> outcomes = runConcurrently(2, List.<Callable<Object>>of(
                () -> service.drop("A"),
                () -> service.enroll("C")
        ));

        assertEquals(dropped("B"), outcomes.get(0));
        assertEquals(EnrollmentResult.WAITLISTED, outcomes.get(1));
        assertState(service, Set.of("B"), "C");
    }

    @RepeatedTest(20)
    void concurrentSimultaneousDropsPromoteEarliestWaitlistedLearners() throws Exception {
        Set<String> eligible = eligibleSet("A", "B", "C", "D", "E");
        CourseOfferingService service = new CourseOfferingService(2, eligible::contains);
        for (String id : List.of("A", "B", "C", "D", "E")) {
            service.enroll(id);
        }

        List<DropResult> drops = runConcurrently(2, List.of(
                () -> service.drop("A"),
                () -> service.drop("B")
        ));

        assertEquals(Set.of(dropped("C"), dropped("D")), new HashSet<>(drops));
        assertState(service, Set.of("C", "D"), "E");
    }

    @RepeatedTest(20)
    void concurrentEligibilityRevocationDuringDropProducesConsistentSerialOutcome() throws Exception {
        Set<String> eligible = eligibleSet("A", "B", "C");
        CourseOfferingService service = new CourseOfferingService(1, eligible::contains);
        for (String id : List.of("A", "B", "C")) {
            service.enroll(id);
        }

        List<Object> outcomes = runConcurrently(2, List.<Callable<Object>>of(
                () -> service.drop("A"),
                () -> {
                    eligible.remove("B");
                    return Boolean.TRUE;
                }
        ));

        DropResult dropOutcome = (DropResult) outcomes.get(0);
        if (dropped("B").equals(dropOutcome)) {
            assertState(service, Set.of("B"), "C");
        } else {
            assertEquals(new DropResult.Dropped(Optional.of("C"), List.of("B")), dropOutcome);
            assertState(service, Set.of("C"));
        }
    }

    @RepeatedTest(20)
    void concurrentBurstEnrollmentAndSequentialDrainPreservesFifoOrder() throws Exception {
        Set<String> eligible = ConcurrentHashMap.newKeySet();
        CourseOfferingService service = new CourseOfferingService(3, eligible::contains);

        List<Callable<EnrollmentResult>> tasks = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String learnerId = "learner-" + i;
            eligible.add(learnerId);
            tasks.add(() -> service.enroll(learnerId));
        }

        List<EnrollmentResult> outcomes = runConcurrently(8, tasks);
        CourseOfferingService.OfferingSnapshot snapshot = service.snapshot();
        assertEquals(3, snapshot.enrolled().size());
        assertEquals(5, snapshot.waitlist().size());

        for (int i = 0; i < 8; i++) {
            String learnerId = "learner-" + i;
            boolean isEnrolled = snapshot.enrolled().contains(learnerId);
            assertEquals(!isEnrolled, snapshot.waitlist().contains(learnerId));
            assertEquals(isEnrolled ? EnrollmentResult.ENROLLED : EnrollmentResult.WAITLISTED, outcomes.get(i));
        }

        ArrayDeque<String> activeEnrolled = new ArrayDeque<>(snapshot.enrolled());
        for (String expectedPromoted : snapshot.waitlist()) {
            String dropping = activeEnrolled.removeFirst();
            assertEquals(dropped(expectedPromoted), service.drop(dropping));
            activeEnrolled.addLast(expectedPromoted);
        }
        assertState(service, Set.copyOf(activeEnrolled));
    }

    private static Set<String> eligibleSet(String... ids) {
        Set<String> set = ConcurrentHashMap.newKeySet();
        set.addAll(Arrays.asList(ids));
        return set;
    }

    private static DropResult.Dropped dropped(String promotedId) {
        return new DropResult.Dropped(Optional.ofNullable(promotedId), List.of());
    }

    private static void assertState(CourseOfferingService service, Set<String> expectedEnrolled, String... expectedWaitlist) {
        CourseOfferingService.OfferingSnapshot snap = service.snapshot();
        assertEquals(expectedEnrolled, snap.enrolled());
        assertEquals(List.of(expectedWaitlist), snap.waitlist());
        assertTrue(snap.enrolled().size() <= snap.capacity(), "Enrollment exceeded capacity");
        assertTrue(Collections.disjoint(snap.enrolled(), snap.waitlist()), "Learner present in both enrolled and waitlist");
        if (!snap.waitlist().isEmpty()) {
            assertEquals(snap.capacity(), snap.enrolled().size(), "Non-empty waitlist while seats remain open");
        }
    }

    private static <T> List<T> runConcurrently(int threads, List<Callable<T>> tasks) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CyclicBarrier startGate = new CyclicBarrier(tasks.size());
            List<Future<T>> futures = new ArrayList<>(tasks.size());
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<T> results = new ArrayList<>(tasks.size());
            for (Future<T> future : futures) {
                results.add(future.get(10, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }
}
