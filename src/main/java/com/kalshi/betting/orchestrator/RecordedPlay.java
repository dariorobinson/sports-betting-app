package com.kalshi.betting.orchestrator;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.kalshi.betting.orchestrator.tool.RecordPlayTool;

/**
 * One recommended play, captured directly from a {@link RecordPlayTool} call rather than parsed out
 * of free-text prose. Existing so the scheduler can dedupe, floor-filter, band-sort, and format the
 * final report in plain deterministic Java — no second/third Anthropic call needed just to clean up
 * free-text prose after the fact, which is what made this whole pipeline slow and expensive to run.
 * <p>
 * {@code @JsonIgnoreProperties(ignoreUnknown = true)} matters here specifically because this record
 * also gets persisted/reloaded as JSON by {@code PlayRecordStore} (not just serialized one-way for a
 * tool result): Jackson auto-serializes {@link #isPlayerProp()} as a bean-style {@code "playerProp"}
 * property even though it isn't a record component, so without this annotation, reading a
 * previously-written file back fails with an unrecognized-property error — confirmed live as the
 * cause of a real data-loss incident, where that failure was silently swallowed by
 * {@code PlayRecordStore#loadAll} and an empty list was written back over real persisted history.
 *
 * @param playerName empty string (never null) for a team-level market (Moneyline/Spread/Point
 *                    Total/Team Total/Both Teams to Score) — only set for an individual player prop,
 *                    and used as the "one play per player, any market type" dedup key.
 * @param eventTicker the Kalshi event this play belongs to — used to check combo eligibility
 *                     ({@code SportsCatalogService#isComboEligible}) before the play is ever shown.
 * @param marketTicker the one specific Kalshi market ticker this play recommends a side on — used to
 *                      look up the real settlement result after the game ends
 *                      ({@code PlayGradingService}).
 * @param recommendedSide "yes" or "no" — which side of marketTicker is being recommended; compared
 *                         against that market's settled {@code result} to grade the play.
 * @param confidenceUnits 1-5 sizing advice shown to the user (e.g. "3u") — 1u is the floor every play
 *                         gets by default; the model's self-reported {@link RecordPlayTool#confidenceFactor}
 *                         and {@link RecordPlayTool#confidenceUnits} are capped in Java by {@link #from}
 *                         (see {@code unitsCeilingForFactor}) so a play can't claim a high unit count
 *                         without naming a real reason, the same prompt-plus-Java-backstop pattern
 *                         already used for the gap/estimate floor.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RecordedPlay(String league, String displaySubject, String marketType, String line,
                            String americanOdds, int impliedProbabilityPercent, int estimatedProbabilityPercent,
                            String reasoning, String playerName, String eventTicker, String marketTicker,
                            String recommendedSide, int confidenceUnits) {

    public int gap() {
        return Math.abs(estimatedProbabilityPercent - impliedProbabilityPercent);
    }

    public boolean isPlayerProp() {
        return playerName != null && !playerName.isBlank();
    }

    /** Builds a line for the required report format: "{subject} — {market}: {line} — {odds} ({implied}%
     *  implied, your estimate: {estimate}%) {units}u" followed by the reasoning sentence. */
    public String format() {
        return "%s — %s: %s — %s (%d%% implied, your estimate: %d%%) %du\n%s"
                .formatted(displaySubject, marketType, line, americanOdds,
                        impliedProbabilityPercent, estimatedProbabilityPercent, confidenceUnits, reasoning);
    }

    /** How high confidenceUnits is allowed to go, based purely on the model's self-reported
     *  {@link RecordPlayTool#confidenceFactor} — a mechanically-checkable ceiling, not a prompt-only
     *  rule, same lesson this app has already learned for the gap/estimate floor itself. 1u is the
     *  floor every play gets regardless of factor. Anything over 2u should be rare: {@code HOT_STREAK},
     *  {@code INJURY_OR_ROLE_CHANGE}, and {@code PROVEN_MATCHUP_HISTORY} are each an ordinary single
     *  structural reason and are capped at 2 — a short run of good individual form in particular is
     *  exactly the kind of signal that regresses, and real-money losses on hot-streak-driven higher-unit
     *  plays are why that cap exists. Only {@code EXCEPTIONAL_MISMATCH} (a severe, clearly verifiable
     *  advantage — e.g. a star defender out and replaced by a clearly overmatched backup guarding this
     *  exact star attacker, or the league's best team facing a significantly weaker opponent) is allowed
     *  up to {@link #unitsCeilingForGap}. An unrecognized or missing factor (including the default
     *  {@code "NONE"}) fails closed to 1, the same way a missing required field elsewhere in this
     *  pipeline fails closed rather than silently granting the model's own preferred value. */
    private static int unitsCeilingForFactor(String confidenceFactor, int gap) {
        String factor = confidenceFactor == null ? "" : confidenceFactor.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (factor) {
            case "HOT_STREAK", "INJURY_OR_ROLE_CHANGE", "PROVEN_MATCHUP_HISTORY" -> 2;
            case "EXCEPTIONAL_MISMATCH" -> unitsCeilingForGap(gap);
            default -> 1;
        };
    }

    /** The absolute ceiling confidenceUnits can reach once a factor has unlocked more than the 1u
     *  floor, based purely on the measured probability gap ({@link #gap()}) — every play reaching this
     *  already has gap() &gt;= 10 (see {@code ValuePlayScheduler.MIN_GAP_PERCENT}), so the bands start
     *  there. */
    private static int unitsCeilingForGap(int gap) {
        if (gap >= 35) {
            return 5;
        }
        if (gap >= 25) {
            return 4;
        }
        if (gap >= 15) {
            return 3;
        }
        return 2;
    }

    /** Null-safe construction straight from a tool call's parsed fields; returns null (caller logs
     *  and skips) if any field required to render a play is missing — a non-strict tool schema can't
     *  guarantee the model actually populated everything. {@code confidenceUnits} is the one
     *  exception: missing defaults to the most conservative 1u rather than dropping an otherwise valid
     *  play over a secondary field. */
    static RecordedPlay from(RecordPlayTool t) {
        if (isBlank(t.league) || isBlank(t.displaySubject) || isBlank(t.marketType) || isBlank(t.line)
                || isBlank(t.americanOdds) || isBlank(t.reasoning) || isBlank(t.eventTicker)
                || isBlank(t.marketTicker) || isBlank(t.recommendedSide)
                || !(t.recommendedSide.trim().equalsIgnoreCase("yes") || t.recommendedSide.trim().equalsIgnoreCase("no"))
                || t.impliedProbabilityPercent == null || t.estimatedProbabilityPercent == null) {
            return null;
        }
        int gap = Math.abs(t.estimatedProbabilityPercent - t.impliedProbabilityPercent);
        int requestedUnits = t.confidenceUnits == null ? 1 : t.confidenceUnits;
        int units = Math.clamp(requestedUnits, 1, unitsCeilingForFactor(t.confidenceFactor, gap));
        return new RecordedPlay(t.league.trim(), t.displaySubject.trim(), t.marketType.trim(), t.line.trim(),
                t.americanOdds.trim(), t.impliedProbabilityPercent, t.estimatedProbabilityPercent,
                t.reasoning.trim(), t.playerName == null ? "" : t.playerName.trim(), t.eventTicker.trim(),
                t.marketTicker.trim(), t.recommendedSide.trim().toLowerCase(java.util.Locale.ROOT), units);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
