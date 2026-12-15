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

    @JsonPropertyDescription("Your conviction in this specific play, as a whole number of units from "
            + "1 (lowest conviction) to 5 (highest) — advises how much more the user should size this "
            + "play relative to another. This is NOT just a restatement of the probability gap — weigh "
            + "the SPECIFIC game factors behind your reasoning: a bigger/clearer edge plus a favorable "
            + "structural reason (e.g. a starter is out and replaced by a clearly weaker backup, or "
            + "this exact player has a strong track record specifically against this exact opponent) "
            + "deserves more units; a tougher or less certain matchup deserves fewer, even if the raw "
            + "estimate-vs-implied gap looks similar to a more clear-cut play. Default to something in "
            + "the 2-3 range for an ordinary clear edge; reserve 4-5 for a play where multiple factors "
            + "stack in your favor, and 1 for a play you'd still include but have real reservations "
            + "about.")
    public Integer confidenceUnits;

    @Override
    public String get() {
        return "Recorded.";
    }
}
