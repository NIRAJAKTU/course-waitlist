package com.schwab.waitlist;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Thread-safe in-memory enrollment, drop, and FIFO waitlist-promotion slice for a single course offering.
 */
public final class CourseOfferingService {

    public record OfferingSnapshot(int capacity, Set<String> enrolled, List<String> waitlist) {
        public OfferingSnapshot {
            if (capacity <= 0) {
                throw new IllegalArgumentException("Capacity must be positive");
            }
            Objects.requireNonNull(enrolled, "enrolled must not be null");
            Objects.requireNonNull(waitlist, "waitlist must not be null");
            enrolled = Set.copyOf(enrolled);
            waitlist = List.copyOf(waitlist);
        }

        public int availableSeats() {
            return capacity - enrolled.size();
        }
    }

    private final int capacity;
    private final EligibilityPolicy eligibilityPolicy;
    private final Object lock = new Object();
    private final Set<String> enrolled = new HashSet<>();
    private final LinkedHashSet<String> waitlist = new LinkedHashSet<>();

    public CourseOfferingService(int capacity, EligibilityPolicy eligibilityPolicy) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Capacity must be positive, got: " + capacity);
        }
        this.capacity = capacity;
        this.eligibilityPolicy = Objects.requireNonNull(eligibilityPolicy, "eligibilityPolicy must not be null");
    }

    public EnrollmentResult enroll(String learnerId) {
        if (!isValidLearnerId(learnerId)) {
            return EnrollmentResult.INVALID_LEARNER_ID;
        }
        synchronized (lock) {
            if (enrolled.contains(learnerId)) {
                return EnrollmentResult.ALREADY_ENROLLED;
            }
            if (waitlist.contains(learnerId)) {
                return EnrollmentResult.ALREADY_WAITLISTED;
            }
            if (!eligibilityPolicy.isEligible(learnerId)) {
                return EnrollmentResult.INELIGIBLE;
            }
            if (enrolled.size() < capacity) {
                enrolled.add(learnerId);
                return EnrollmentResult.ENROLLED;
            }
            waitlist.add(learnerId);
            return EnrollmentResult.WAITLISTED;
        }
    }

    public DropResult drop(String learnerId) {
        if (!isValidLearnerId(learnerId)) {
            return DropResult.Rejected.INVALID_LEARNER_ID;
        }
        synchronized (lock) {
            if (!enrolled.contains(learnerId)) {
                return DropResult.Rejected.NOT_ENROLLED;
            }

            // Evaluate eligibility candidates before mutating sets so an unexpected policy exception
            // leaves enrollment, capacity, and waitlist state completely unchanged.
            List<String> skippedIneligible = new ArrayList<>();
            String promoted = null;
            for (String candidate : waitlist) {
                if (eligibilityPolicy.isEligible(candidate)) {
                    promoted = candidate;
                    break;
                }
                skippedIneligible.add(candidate);
            }

            enrolled.remove(learnerId);
            for (String ineligible : skippedIneligible) {
                waitlist.remove(ineligible);
            }
            if (promoted != null) {
                waitlist.remove(promoted);
                enrolled.add(promoted);
            }
            return new DropResult.Dropped(Optional.ofNullable(promoted), skippedIneligible);
        }
    }

    public OfferingSnapshot snapshot() {
        synchronized (lock) {
            return new OfferingSnapshot(capacity, Set.copyOf(enrolled), List.copyOf(waitlist));
        }
    }

    private static boolean isValidLearnerId(String learnerId) {
        return learnerId != null && !learnerId.isBlank() && learnerId.equals(learnerId.strip());
    }
}
