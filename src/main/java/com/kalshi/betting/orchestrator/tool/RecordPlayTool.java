package com.kalshi.betting.orchestrator.tool;

import com.fasterxml.jackson.annotation.JsonClassDescription;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;

import java.util.function.Supplier;

@JsonClassDescription("Call this ONCE for EACH play you're recommending — this is how plays get "
        + "reported now, not by writing them out as text. Call it zero times if nothing clears the "
        + "bar for this task. Do not ALSO describe the play in your final text response; your text "
        + "response for this task is used only for the GAMES_CHECKED line described in your "
        + "instructions, nothing else.")
public class RecordPlayTool implements Supplier<String> {

    @JsonPropertyDescription("Short league/competition label, e.g. \"NBA\", \"NCAAF\", \"UEFA Nations League\".")
    public String league;

    @JsonPropertyDescription("The exact text to show before the dash, e.g. \"(Dallas) vs Golden State\" "
            + "for a team game-line play (parens around the side you're recommending), or just the "
            + "player's name, e.g. \"Jalen Brunson\", for a player prop.")
    public String displaySubject;

    @JsonPropertyDescription("Market type, e.g. \"Moneyline\", \"Spread\", \"Point Total\", \"Team "
            + "Total\", \"Points (player prop)\", \"Both Teams to Score\".")
    public String marketType;

    @JsonPropertyDescription("The specific line/side being recommended, e.g. \"Dallas to win\", \"Over "
            + "49.5\", \"25+ points\", \"Both Teams to Score: Yes\".")
    public String line;

    @JsonPropertyDescription("The pre-computed American odds for the recommended side exactly as given "
            + "by the tool results, e.g. \"-178\" or \"+223\" — never compute this yourself.")
    public String americanOdds;

    @JsonPropertyDescription("Kalshi's own implied probability for the recommended side, as a whole "
            + "number 0-100 (e.g. 64 for 64%) — use the pre-computed *ImpliedProbability field "
            + "verbatim, never compute it yourself.")
    public Integer impliedProbabilityPercent;

    @JsonPropertyDescription("Your own stats-based probability estimate for this play, as a whole "
            + "number 0-100.")
    public Integer estimatedProbabilityPercent;

    @JsonPropertyDescription("One short sentence of stats-driven reasoning for the gap between your "
            + "estimate and Kalshi's implied probability.")
    public String reasoning;

    @JsonPropertyDescription("The player's name if this is an individual player prop (e.g. \"Jalen "
            + "Brunson\") — leave this as an empty string for a team-level market (Moneyline/Spread/"
            + "Point Total/Team Total/Both Teams to Score). Used to make sure the same player is never "
            + "recommended twice across different prop types.")
    public String playerName;

    @JsonPropertyDescription("The exact eventTicker value from the board data's CompactGame entry for "
            + "this play's game — copy it verbatim character-for-character, never guess or "
            + "reconstruct it. Used to verify this specific play is actually combo-eligible on Kalshi "
            + "before it's shown to the user.")
    public String eventTicker;

    @JsonPropertyDescription("The exact ticker value from the board data's CompactMarket entry for "
            + "this specific play — copy it verbatim character-for-character, never guess or "
            + "reconstruct it. This is the one specific market (not the whole event) being "
            + "recommended; used to check the real settlement result after the game ends.")
    public String marketTicker;

    @JsonPropertyDescription("Either \"yes\" or \"no\" — whether you're recommending buying YES or NO "
            + "on marketTicker. Almost always \"yes\", since the board data already gives you "
            + "yes-side pricing matching your line. Use \"no\" only when you're recommending the "
            + "opposite of what that ticker's yes side states (e.g. recommending Under when the "
            + "ticker's own label is an Over line) — in that case make sure americanOdds and "
            + "impliedProbabilityPercent are the NO side's numbers, not the yes side's.")
    public String recommendedSide;

    @JsonPropertyDescription("The ONE specific reason, if any, that this play deserves MORE than the "
            + "baseline 1 unit — real money is sized off this, so it must be exactly one of these "
            + "values, chosen honestly: "
            + "\"NONE\" — the default; the play clears the probability bar but has no additional "
            + "distinguishing factor, so it stays at 1u. Most plays should land here. "
            + "\"INJURY_OR_ROLE_CHANGE\" — a starter is ruled out/limited and replaced by a weaker or "
            + "unproven backup, an ordinary structural change for this specific game. Capped at 2u. "
            + "\"PROVEN_MATCHUP_HISTORY\" — this exact player or team has a real, multi-game track "
            + "record of outperforming specifically against this exact opponent, not just a general "
            + "trend. Capped at 2u. "
            + "\"HOT_STREAK\" — strong recent individual form (roughly last 2-4 games) with no "
            + "structural explanation beyond the player being hot right now. Use this sparingly and "
            + "honestly — a short hot streak is exactly the kind of signal that regresses, so it can "
            + "never unlock more than 2u by itself no matter how wide the gap looks. "
            + "\"EXCEPTIONAL_MISMATCH\" — reserve this for a SEVERE, clearly verifiable advantage, not "
            + "just a notable one: e.g. a star defender is out and replaced by a CLEARLY overmatched "
            + "backup guarding this exact star attacker, or the league's best team is facing a "
            + "significantly worse opponent. This is the ONLY value that can exceed 2u, and it should "
            + "be rare — most games, even ones with a real edge, do not reach this bar. "
            + "Never invent a factor just to justify a number you already had in mind.")
    public String confidenceFactor;

    @JsonPropertyDescription("Your conviction in this specific play, as a whole number of units from "
            + "1 (baseline — most plays land here) to 5 (highest, reserved for an EXCEPTIONAL_MISMATCH "
            + "on a very wide gap). 1u is the default for any play that simply clears the probability "
            + "bar with confidenceFactor=NONE — do not default to 2 or 3 just because the numbers look "
            + "good. Anything over 2u should be rare and requires confidenceFactor=EXCEPTIONAL_MISMATCH "
            + "specifically — every other factor is capped at 2u regardless of what you request here. "
            + "Java clamps the final value based on confidenceFactor and the size of your probability "
            + "edge, so inflating this number without real justification has no effect.")
    public Integer confidenceUnits;

    @Override
    public String get() {
        return "Recorded.";
    }
}
