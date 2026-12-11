package com.schwab.waitlist;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

public sealed interface DropResult permits DropResult.Dropped, DropResult.Rejected {

    record Dropped(Optional<String> promotedLearner, List<String> skippedIneligible) implements DropResult {
        public Dropped {
            Objects.requireNonNull(promotedLearner, "promotedLearner must not be null");
            Objects.requireNonNull(skippedIneligible, "skippedIneligible must not be null");
            skippedIneligible = List.copyOf(skippedIneligible);
        }
    }

    enum Rejected implements DropResult {
        NOT_ENROLLED,
        INVALID_LEARNER_ID
    }
}
