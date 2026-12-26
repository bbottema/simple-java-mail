package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Additional histories around the retained-pool replay, including the recovery control. */
@Timeout(30)
class RetainedRoutePolicyTest {
    @ParameterizedTest
    @CsvSource({"true,false", "false,true", "true,true"})
    void everyBypassedStageKeepsItsOwnPolicyDuringDrainAndClusterReuse(final boolean shared, final boolean drain)
            throws Exception {
        new RetainedPoolReplay().busyPrimary(shared, drain, null);
    }

    @ParameterizedTest
    @CsvSource({"recover-middle, B", "recover-middle while-claiming, denied", "recover-middle while-retiring, B",
            "recover-middle while-claiming permit, B", "recover-middle while-claiming fail-both, denied", "recover refuse-middle, A"})
    void onlyCheckStagesStillBypassedAtHandoff(final String events, final String next) throws Exception {
        final var inputs = List.of(("batch first " + events + " next finish").split(" "));
        final var results = new ArrayList<String>();
        new RetainedScopeReplay(inputs, false, (checkpoint, value) -> results.add(value)).run();
        assertThat(results).containsExactly("C", next, "released");
    }

    @ParameterizedTest
    @EnumSource(value = RetainedPoolReplay.Refusal.class, names = {"BEFORE_A", "AFTER_B"})
    void refusalBeforeAOrAfterB(final RetainedPoolReplay.Refusal event) throws Exception {
        new RetainedPoolReplay().checkBusyRoute(event, null);
    }

    @ParameterizedTest
    @CsvSource({"A,B", "B,A", "A,none"})
    void anotherBorrowerWinsBetweenSelectionAndClaim(final String due, final String denied) throws Exception {
        new RetainedPoolReplay().anotherBorrowerWinsBetweenSelectionAndClaim(due, denied);
    }
}
