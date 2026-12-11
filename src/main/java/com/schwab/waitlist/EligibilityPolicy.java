package com.schwab.waitlist;

/**
 * Evaluates whether a learner currently satisfies the offering's prerequisite requirement.
 */
@FunctionalInterface
public interface EligibilityPolicy {
    boolean isEligible(String learnerId);
}
