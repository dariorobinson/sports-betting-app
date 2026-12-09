package com.kalshi.betting.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.kalshi.betting.orchestrator.RecordedPlay;

import java.time.LocalDate;

/**
 * One recorded play plus its grading status, as persisted by {@link PlayRecordStore} — the durable
 * record that lets {@code PlayGradingScheduler} look back at what the 7:30am report actually
 * recommended on a given day and check whether it hit.
 *
 * @param status "PENDING" (not yet settled / not yet checked), "GREEN" (recommended side won), or
 *               "RED" (recommended side lost).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record PlayOutcome(LocalDate datePosted, RecordedPlay play, String status) {

    public static final String PENDING = "PENDING";
    public static final String GREEN = "GREEN";
    public static final String RED = "RED";

    public PlayOutcome withStatus(String newStatus) {
        return new PlayOutcome(datePosted, play, newStatus);
    }
}
