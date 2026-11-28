package com.kalshi.betting.orchestrator.tool;

import com.fasterxml.jackson.annotation.JsonClassDescription;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.kalshi.betting.orchestrator.ToolServices;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Supplier;

@JsonClassDescription("THE starting point for 'find me plays in <sport>' requests. One call returns "
        + "EVERY game line (Moneyline, Spread, Point Total, Team Total), player prop, and game prop "
        + "series for that sport, for TODAY's games only — already same-day filtered, no need to "
        + "call ListGamesTool per market type yourself. Evaluate every market group returned, not "
        + "just Moneyline — the whole point of this tool is full coverage in one shot instead of "
        + "accidentally skipping Spread/Total/Team Total/props. ALSO returns teamRecentForm: a "
        + "team's last ~10 played games (newest first) for EVERY team playing today in this sport's "
        + "Moneyline games (not just high-profile ones) — this already IS the full game-by-game detail "
        + "(a bare scoring average isn't enough to cite specific recent results like \"beat Kentucky "
        + "28-14\"), so GetTeamRecentFormTool is now only for a team this bulk list didn't resolve. "
        + "ALSO returns playerRecentStats: "
        + "the last ~10 games' box-score lines for EVERY player with an active prop market today "
        + "(not just recognizable stars) — THIS, not one-at-a-time GetPlayerRecentStatsTool calls, is "
        + "how you check every single player prop on the board; GetPlayerRecentStatsTool is now only "
        + "for the rare player this bulk list didn't resolve. A player prop you never looked up here "
        + "or via GetPlayerRecentStatsTool must not be recommended. For outdoor sports (NFL, NCAAF, "
        + "soccer — NOT NBA/NCAAMB/NHL, always indoor) ALSO returns gameWeather: current forecast "
        + "conditions for every game today, 'Indoor/Dome' for a roofed stadium. Factor rain/snow/wind/"
        + "extreme temperature into your probability estimate — it suppresses scoring (favors Unders/"
        + "lower Team Totals) and can swing a Moneyline/Spread toward the run-heavier or more "
        + "weather-tested team, regardless of what the season-aggregate stats alone would suggest. "
        + "Each market here is COMPACT "
        + "(ticker, label, implied probability only — no American odds, no 'no' side) to keep a "
        + "100+ game slate's response size sane; before finalizing any recommendation, call GetGameTool "
        + "with that market's eventTicker to get the full odds you're required to report. ALWAYS call "
        + "this fresh for a new 'find me plays' request, even if you already called it earlier in this "
        + "conversation — never reuse an old result as if it's today's, since game data and the actual "
        + "current date change between messages. Each market group also carries espnSport/espnLeague — "
        + "ALWAYS pass those exact values (never a guessed one) when calling GetInjuryReportTool/"
        + "GetTeamRecentFormTool/GetTeamAnalyticsTool/GetPlayerRecentStatsTool for a team/player from "
        + "that group. This matters most for soccer: a country's domestic club league and its national "
        + "team use DIFFERENT ESPN league codes despite sharing a name (confirmed production failure: "
        + "guessing 'esp.1' — Spain's club league, La Liga — for the Spain NATIONAL team playing under "
        + "UEFANL/INTLFRIENDLY, which actually use 'uefa.nations'/'fifa.friendly').")
public class GetSportBoardTool implements Supplier<String> {

    private static final Logger log = LoggerFactory.getLogger(GetSportBoardTool.class);

    @JsonPropertyDescription("One of: NFL, NCAAF, NBA, NCAAMB, NHL, EPL, LALIGA, BUNDESLIGA, SERIEA, "
            + "LIGUE1, MLS, UEFANL (UEFA Nations League), INTLFRIENDLY (international friendlies), "
            + "UCL (UEFA Champions League), UEL (UEFA Europa League), UECL (UEFA Conference League), "
            + "CONMEBOLLIB (Copa Libertadores), CONMEBOLSUD (Copa Sudamericana), CONCACAFNL (CONCACAF "
            + "Nations League), or SOCCER (all 14 soccer competitions combined in one call).")
    public String sport;

    @Override
    public String get() {
        log.info("Calling Kalshi: sport board for sport={}", sport);
        try {
            String result = ToolServices.toJson(ToolServices.sportsCatalogService.getSportBoard(sport));
            log.info("Kalshi response (sport board, sport={}): {}", sport, result);
            return result;
        } catch (Exception e) {
            log.error("Kalshi call failed (sport board, sport={})", sport, e);
            return "Failed to get sport board: " + e.getMessage();
        }
    }
}
