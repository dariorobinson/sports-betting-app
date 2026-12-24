package com.kalshi.betting.sportsdata;

import java.util.List;
import java.util.Map;

/** A player's most recent game box-score lines, newest first — for player-prop reasoning (e.g.
 *  "scored 25+ points in 8 of his last 10 games"). {@code stats} is keyed by ESPN's own unique stat
 *  field name (e.g. "points", "passingTouchdowns", "rushingTouchdowns") rather than fixed fields,
 *  since the stat set varies by sport — see {@code EspnAthleteGameLogResponse}'s javadoc for why this
 *  must be the unique field name and not ESPN's shorter on-screen abbreviation, which can repeat
 *  across stat categories for the same player (e.g. a QB's passing TD and rushing TD would otherwise
 *  both be called just "TD" and silently collide). */
public record PlayerRecentStats(String player, List<Game> recentGames) {

    public record Game(String date, String opponent, String result, Map<String, String> stats) {
    }
}
