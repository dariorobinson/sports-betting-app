package com.kalshi.betting.scheduler;

import com.kalshi.betting.discord.DiscordMessages;
import com.kalshi.betting.orchestrator.OrchestratorService;
import com.kalshi.betting.orchestrator.RecordedPlay;
import com.kalshi.betting.orchestrator.ToolServices;
import com.kalshi.betting.service.PlayRecordStore;
import com.kalshi.betting.service.SportsCatalogService;
import com.kalshi.betting.sportsdata.PlayerRecentStats;
import com.kalshi.betting.sportsdata.TeamInjuryReport;
import com.kalshi.betting.sportsdata.TeamRecentForm;
import com.kalshi.betting.web.dto.CompactMarket;
import com.kalshi.betting.web.dto.SportBoard;
import net.dv8tion.jda.api.JDA;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Daily, fully autonomous "value play" research report — this app's entire remaining purpose. Does
 * NOT place any bet; it DMs a list of recommended plays with the stats behind each one, backed by
 * real research (ESPN analytics + server-side web search, see {@link OrchestratorService}), so the
 * user can decide and bet manually.
 * <p>
 * Runs one independent {@link OrchestratorService#chatOnceForPlays} call per (sport, market-category)
 * task (see {@link #CATEGORY_TEMPLATES}) rather than one giant survey across everything, or even one
 * call per sport — both of those reliably produced only partial coverage in production (a single
 * sport-wide call would research game lines OR player props, never both, leaving the user to
 * manually ask follow-up chat questions for the rest, defeating the point of an autonomous scheduled
 * report). Scoping each call to one narrow (sport, category) slice gives it a full iteration budget
 * of its own and keeps each individual research task small enough to actually exhaust. Each task
 * reports its plays via structured {@link com.kalshi.betting.orchestrator.tool.RecordPlayTool} calls
 * instead of free-text prose, so {@link #runTasks} can dedupe/floor-filter/band-sort/format the final
 * combined report in plain Java — no extra Anthropic calls needed just to clean up free text after
 * the fact, which is what made this whole pipeline slow and expensive before this was added.
 * <p>
 * How many actual tasks a template turns into is decided FRESH each run by {@link #buildTasksForToday(java.util.List)}
 * based on today's real game count per sport — a fixed one-task-per-category count was still not
 * enough on a busy day: confirmed in production that soccer's 14 combined competitions needed
 * splitting by competition cluster, and a follow-up chat question routinely surfaced a real play that
 * a single oversized scheduled task had missed. The same dynamic split now applies to every sport, not
 * just soccer — a quiet day still runs its normal small task count, a busy one gets more, narrower
 * sub-tasks instead of asking one task to go deep on more games than it reliably can. Every play is
 * same-day only (see {@code docs/instructions.md}) — this is a same-day research tool, not a
 * multi-day/swing-trade one.
 */
@Component
public class ValuePlayScheduler {

    private static final Logger log = LoggerFactory.getLogger(ValuePlayScheduler.class);
    private static final String ZONE = "America/Chicago";

    /** One research task per (sport, market-category) pair — NOT one task per sport. Bundling every
     *  market category for a sport into a single prompt (the original design) reliably produced only
     *  partial coverage in production: asked once for "all NBA markets," the model would research
     *  just game lines OR just player props, never reliably both, requiring the user to manually ask
     *  follow-up chat questions to get the rest — exactly the outcome a fully autonomous scheduled
     *  report should never require. Splitting each sport's game-lines and props into separate tasks
     *  gives each one its own full tool-iteration budget and a narrow enough scope to actually
     *  exhaust, the same fix already applied once before at the sport level (see the class javadoc).
     *  {@code assignedGames} is the exact game list this task is responsible for (the whole slate for
     *  an unsplit task, one chunk for a split one) — kept so {@link #runResearch()} can check the
     *  model's own GAMES_CHECKED confirmation against it afterward and log a warning if any assigned
     *  game went unreported, rather than just trusting the "evaluate every game" instruction blindly. */
    private record SportTask(String label, String prompt, List<String> assignedGames) {
    }

    /** One (sport key, category) template — the fixed instruction body for a research category,
     *  BEFORE deciding how many actual {@link SportTask}s it turns into for today (see
     *  {@link #buildTasksForToday}). Kept separate from {@code SportTask} itself because the same
     *  template can produce one task on a quiet day or several on a busy one. */
    private record CategoryTemplate(String sportKey, String label, String prompt) {
    }

    /** Above this many games today, a category template is split into multiple {@link SportTask}s,
     *  each scoped to a named subset of games, instead of one task trying to cover the whole slate in
     *  depth — confirmed in production that an oversized single task (first seen with soccer's 14
     *  combined competitions, up to 55 series in one call) reliably goes shallow on part of the board.
     *  8 is a starting heuristic (not an empirically measured ceiling) matched to the busiest normal
     *  night for NFL/NBA/NHL — tune it if a specific sport still comes up short at this size. */
    private static final int GAMES_PER_TASK_THRESHOLD = 8;
    /** Hard cap on how many sub-tasks one category template can split into, regardless of game count —
     *  without this, a 90+ game College Football Saturday would divide into a dozen-plus tasks at the
     *  threshold above. Busy sports instead get a few bigger chunks rather than many tiny ones. */
    private static final int MAX_SPLIT_PARTS = 4;
    /** Matches the "GAMES_CHECKED: ..." line every task is asked to append (see
     *  {@link #VALUE_METHODOLOGY}) — the one piece of structured, machine-checkable signal about
     *  which games a task's response actually covered, since the required play-list format itself
     *  deliberately says nothing about games that didn't produce a play (see
     *  {@code docs/instructions.md}'s "say nothing about it" rule), which otherwise makes coverage
     *  unverifiable from the visible report alone. */
    private static final Pattern GAMES_CHECKED_PATTERN = Pattern.compile("(?m)^GAMES_CHECKED:\\s*(.*)$");

    private static final List<CategoryTemplate> CATEGORY_TEMPLATES = List.of(
            new CategoryTemplate("NCAAF", "College Football — Game Lines", """
                    Call GetSportBoardTool with sport="NCAAF". Evaluate EVERY game-line market group it \
                    returns for today's games — Moneyline, Spread, Point Total, and Team Total — not just \
                    Moneyline. Pull both teams' recent scoring trend (GetTeamRecentFormTool), not just \
                    their season-aggregate record."""),
            new CategoryTemplate("NCAAF", "College Football — Team Touchdowns", """
                    Call GetSportBoardTool with sport="NCAAF". Evaluate ONLY the "Team Touchdowns (game \
                    prop)" market group for today's games — ignore every other market group, those are \
                    covered by separate tasks (no individual player props exist for this sport on Kalshi, \
                    only team-level ones). Pull both teams' recent scoring/stat trend \
                    (GetTeamRecentFormTool) to back each play, not just their season-aggregate record."""),
            new CategoryTemplate("NCAAF", "College Football — Team Rushing Yards", """
                    Call GetSportBoardTool with sport="NCAAF". Evaluate ONLY the "Team Rushing Yards (game \
                    prop)" market group for today's games — ignore every other market group, those are \
                    covered by separate tasks. Pull both teams' recent scoring/stat trend \
                    (GetTeamRecentFormTool) to back each play, not just their season-aggregate record."""),
            new CategoryTemplate("NCAAF", "College Football — Team Receiving Yards", """
                    Call GetSportBoardTool with sport="NCAAF". Evaluate ONLY the "Team Receiving Yards \
                    (game prop)" market group for today's games — ignore every other market group, those \
                    are covered by separate tasks. Pull both teams' recent scoring/stat trend \
                    (GetTeamRecentFormTool) to back each play, not just their season-aggregate record."""),
            new CategoryTemplate("NCAAF", "College Football — Team Sacks", """
                    Call GetSportBoardTool with sport="NCAAF". Evaluate ONLY the "Team Sacks (game prop)" \
                    market group for today's games — ignore every other market group, those are covered \
                    by separate tasks. Pull both teams' recent scoring/stat trend (GetTeamRecentFormTool) \
                    to back each play, not just their season-aggregate record."""),
            new CategoryTemplate("NCAAF", "College Football — Team Interceptions", """
                    Call GetSportBoardTool with sport="NCAAF". Evaluate ONLY the "Team Interceptions (game \
                    prop)" market group for today's games — ignore every other market group, those are \
                    covered by separate tasks. Pull both teams' recent scoring/stat trend \
                    (GetTeamRecentFormTool) to back each play, not just their season-aggregate record."""),
            new CategoryTemplate("SOCCER", "Soccer — Game Lines", """
                    Call GetSportBoardTool with sport="SOCCER" (all 14 soccer competitions in one call). \
                    Evaluate EVERY game-line market group for today's games — Moneyline, Spread, Point \
                    Total, and Team Total (note: Team Total doesn't exist for CONCACAFNL — skip it only \
                    for that one) — not just one market type. Apply extra scrutiny to Moneyline \
                    specifically (soccer's draw outcome makes it a structurally weaker fit than a clean \
                    over/under line), but don't skip it outright if the data shows a real gap. Pull \
                    recent form (GetTeamRecentFormTool) and head-to-head for both teams."""),
            new CategoryTemplate("SOCCER", "Soccer — Anytime Goalscorer", """
                    Call GetSportBoardTool with sport="SOCCER" (all 14 soccer competitions in one call). \
                    Evaluate ONLY the Anytime Goalscorer market groups for today's games across all \
                    competitions (note: doesn't exist for UEL, UECL, CONMEBOLLIB, CONMEBOLSUD, or \
                    CONCACAFNL — just skip those) — ignore Both Teams to Score, that's covered by a \
                    separate task. Back every goalscorer prop with the player's recent scoring form."""),
            new CategoryTemplate("SOCCER", "Soccer — Both Teams to Score", """
                    Call GetSportBoardTool with sport="SOCCER" (all 14 soccer competitions in one call). \
                    Evaluate ONLY the Both Teams to Score market groups for today's games across all \
                    competitions — ignore Anytime Goalscorer, that's covered by a separate task. Back \
                    each one with both teams' recent scoring/conceding trend (GetTeamRecentFormTool)."""),
            new CategoryTemplate("NFL", "NFL — Game Lines", """
                    Call GetSportBoardTool with sport="NFL". Evaluate EVERY game-line market group it \
                    returns for today's games — Moneyline, Spread, Point Total, and Team Total — not just \
                    Moneyline. Back every play with standings/head-to-head/recent form \
                    (GetTeamAnalyticsTool + GetTeamRecentFormTool)."""),
            new CategoryTemplate("NFL", "NFL — Passing Yards", """
                    Call GetSportBoardTool with sport="NFL". Evaluate ONLY the "Passing Yards (player \
                    prop)" market group for today's games — ignore every other player-prop category, \
                    those are covered by separate tasks. Back every single prop with \
                    GetPlayerRecentStatsTool for that player's last ~10 games — do not recommend one you \
                    haven't pulled recent game logs for."""),
            new CategoryTemplate("NFL", "NFL — Rushing Yards", """
                    Call GetSportBoardTool with sport="NFL". Evaluate ONLY the "Rushing Yards (player \
                    prop)" market group for today's games — ignore every other player-prop category, \
                    those are covered by separate tasks. Back every single prop with \
                    GetPlayerRecentStatsTool for that player's last ~10 games — do not recommend one you \
                    haven't pulled recent game logs for."""),
            new CategoryTemplate("NFL", "NFL — Receptions", """
                    Call GetSportBoardTool with sport="NFL". Evaluate ONLY the "Receptions (player prop)" \
                    market group for today's games — ignore every other player-prop category, those are \
                    covered by separate tasks. Back every single prop with GetPlayerRecentStatsTool for \
                    that player's last ~10 games — do not recommend one you haven't pulled recent game \
                    logs for."""),
            new CategoryTemplate("NFL", "NFL — Receiving Yards", """
                    Call GetSportBoardTool with sport="NFL". Evaluate ONLY the "Receiving Yards (player \
                    prop)" market group for today's games — ignore every other player-prop category, \
                    those are covered by separate tasks. Back every single prop with \
                    GetPlayerRecentStatsTool for that player's last ~10 games — do not recommend one you \
                    haven't pulled recent game logs for."""),
            new CategoryTemplate("NFL", "NFL — Passing Touchdowns", """
                    Call GetSportBoardTool with sport="NFL". Evaluate ONLY the "Passing Touchdowns \
                    (player prop)" market group for today's games — ignore every other player-prop \
                    category, those are covered by separate tasks. Back every single prop with \
                    GetPlayerRecentStatsTool for that player's last ~10 games — do not recommend one you \
                    haven't pulled recent game logs for."""),
            new CategoryTemplate("NBA", "NBA — Game Lines", """
                    Call GetSportBoardTool with sport="NBA". Evaluate EVERY game-line market group it \
                    returns for today's games — Moneyline, Spread, Point Total, and Team Total — not just \
                    Moneyline. Back every play with GetTeamAnalyticsTool/GetTeamRecentFormTool."""),
            new CategoryTemplate("NBA", "NBA — Points", """
                    Call GetSportBoardTool with sport="NBA". Evaluate ONLY the "Points (player prop)" \
                    market group for today's games — ignore every other player-prop category, those are \
                    covered by separate tasks. Back every single prop with GetPlayerRecentStatsTool for \
                    that player's last ~10 games — state plainly how many actually cleared the specific \
                    threshold Kalshi is pricing. Do not recommend one you haven't pulled recent game logs \
                    for."""),
            new CategoryTemplate("NBA", "NBA — Rebounds", """
                    Call GetSportBoardTool with sport="NBA". Evaluate ONLY the "Rebounds (player prop)" \
                    market group for today's games — ignore every other player-prop category, those are \
                    covered by separate tasks. Back every single prop with GetPlayerRecentStatsTool for \
                    that player's last ~10 games — state plainly how many actually cleared the specific \
                    threshold Kalshi is pricing. Do not recommend one you haven't pulled recent game logs \
                    for."""),
            new CategoryTemplate("NBA", "NBA — Assists", """
                    Call GetSportBoardTool with sport="NBA". Evaluate ONLY the "Assists (player prop)" \
                    market group for today's games — ignore every other player-prop category, those are \
                    covered by separate tasks. Back every single prop with GetPlayerRecentStatsTool for \
                    that player's last ~10 games — state plainly how many actually cleared the specific \
                    threshold Kalshi is pricing. Do not recommend one you haven't pulled recent game logs \
                    for."""),
            new CategoryTemplate("NBA", "NBA — Steals", """
                    Call GetSportBoardTool with sport="NBA". Evaluate ONLY the "Steals (player prop)" \
                    market group for today's games — ignore every other player-prop category, those are \
                    covered by separate tasks. Back every single prop with GetPlayerRecentStatsTool for \
                    that player's last ~10 games — state plainly how many actually cleared the specific \
                    threshold Kalshi is pricing. Do not recommend one you haven't pulled recent game logs \
                    for."""),
            new CategoryTemplate("NBA", "NBA — Blocks", """
                    Call GetSportBoardTool with sport="NBA". Evaluate ONLY the "Blocks (player prop)" \
                    market group for today's games — ignore every other player-prop category, those are \
                    covered by separate tasks. Back every single prop with GetPlayerRecentStatsTool for \
                    that player's last ~10 games — state plainly how many actually cleared the specific \
                    threshold Kalshi is pricing. Do not recommend one you haven't pulled recent game logs \
                    for."""),
            new CategoryTemplate("NBA", "NBA — Threes Made", """
                    Call GetSportBoardTool with sport="NBA". Evaluate ONLY the "Threes Made (player prop)" \
                    market group for today's games — ignore every other player-prop category, those are \
                    covered by separate tasks. Back every single prop with GetPlayerRecentStatsTool for \
                    that player's last ~10 games — state plainly how many actually cleared the specific \
                    threshold Kalshi is pricing. Do not recommend one you haven't pulled recent game logs \
                    for."""),
            new CategoryTemplate("NCAAMB", "NCAA Men's Basketball", """
                    Call GetSportBoardTool with sport="NCAAMB". Evaluate EVERY market group it returns for \
                    today's games — Moneyline, Spread, Point Total, and Team Total (no individual player \
                    props exist for this sport on Kalshi). Back every play with recent scoring form \
                    (GetTeamRecentFormTool, ESPN league slug "mens-college-basketball") — early season \
                    means limited sample sizes, so say so plainly when a team's recent-form read is thin \
                    rather than overstating confidence."""),
            new CategoryTemplate("NHL", "NHL — Game Lines", """
                    Call GetSportBoardTool with sport="NHL". Evaluate EVERY game-line market group it \
                    returns for today's games — Moneyline, Spread, Point Total (goals), and Team Total — \
                    not just Moneyline. Back every play with standings/head-to-head/recent scoring trend \
                    (GetTeamAnalyticsTool + GetTeamRecentFormTool, ESPN sport="hockey", league="nhl")."""),
            new CategoryTemplate("NHL", "NHL — Goals", """
                    Call GetSportBoardTool with sport="NHL". Evaluate ONLY the "Goals (player prop)" \
                    market group for today's games — ignore every other player/game-prop category, those \
                    are covered by separate tasks. Back every single prop with GetPlayerRecentStatsTool \
                    for that player's last ~10 games — do not recommend one you haven't pulled recent \
                    game logs for."""),
            new CategoryTemplate("NHL", "NHL — Points", """
                    Call GetSportBoardTool with sport="NHL". Evaluate ONLY the "Points (player prop)" \
                    market group for today's games — ignore every other player/game-prop category, those \
                    are covered by separate tasks. Back every single prop with GetPlayerRecentStatsTool \
                    for that player's last ~10 games — do not recommend one you haven't pulled recent \
                    game logs for."""),
            new CategoryTemplate("NHL", "NHL — Assists", """
                    Call GetSportBoardTool with sport="NHL". Evaluate ONLY the "Assists (player prop)" \
                    market group for today's games — ignore every other player/game-prop category, those \
                    are covered by separate tasks. Back every single prop with GetPlayerRecentStatsTool \
                    for that player's last ~10 games — do not recommend one you haven't pulled recent \
                    game logs for."""),
            new CategoryTemplate("NHL", "NHL — Goaltender Saves", """
                    Call GetSportBoardTool with sport="NHL". Evaluate ONLY the "Goaltender Saves (player \
                    prop)" market group for today's games — ignore every other player/game-prop category, \
                    those are covered by separate tasks. Back every single prop with \
                    GetPlayerRecentStatsTool for that goaltender's last ~10 games — do not recommend one \
                    you haven't pulled recent game logs for."""),
            new CategoryTemplate("NHL", "NHL — First Goalscorer", """
                    Call GetSportBoardTool with sport="NHL". Evaluate ONLY the "First Goalscorer (player \
                    prop)" market group for today's games — ignore every other player/game-prop category, \
                    those are covered by separate tasks. Back every single prop with \
                    GetPlayerRecentStatsTool for that player's last ~10 games — do not recommend one you \
                    haven't pulled recent game logs for."""),
            new CategoryTemplate("NHL", "NHL — Goal in First 10 Minutes", """
                    Call GetSportBoardTool with sport="NHL". Evaluate ONLY the "Goal in First 10 Minutes \
                    (game prop)" market group for today's games — ignore every other player/game-prop \
                    category, those are covered by separate tasks. Back each one with both teams' recent \
                    scoring trend (GetTeamRecentFormTool).""")
    );

    /** Shared instruction appended to every sport task. Same-day-only rules already live in
     *  {@code docs/instructions.md} (applies to every call, not just this scheduler) — this is the
     *  value-search framing specific to this scheduled report, plus how to report results now that
     *  {@code RecordPlayTool} does that instead of free-text prose (see the class javadoc for why:
     *  it's what lets {@link #runTasks} dedupe/filter/format everything in plain Java, with no second
     *  or third Anthropic call needed just to clean up what the model already said). */
    private static final String VALUE_METHODOLOGY = """

            Remember: this is a VALUE search, not a safe-favorite search — a play is only worth including \
            if the real stats-based probability you estimate is meaningfully better than Kalshi's own \
            implied probability for that specific line. Use web search only to fill a specific gap the \
            structured ESPN tools don't cover — prefer the structured tools first since their numbers are \
            exact.

            A play only clears the bar if ALL of these are true: your own estimated probability is 75% \
            or higher, your estimate beats Kalshi's implied probability by at least 10 percentage \
            points, AND the American odds on the recommended side are no steeper than -130 (i.e. \
            risking at most 130 to win 100 — any positive odds always satisfy this, it only rules out \
            heavy favorites priced beyond -130). This odds cap is a real-money risk-management rule the \
            user asked for directly: even a play you're highly confident in isn't worth it if being \
            wrong about it costs several times more than a typical win pays. Kalshi's implied \
            probability itself is never a filter on its own — a 20% implied play with an 85% estimate \
            clears the bar just as much as a 60% implied one with a 90% estimate does, AS LONG AS its \
            odds still respect the -130 cap. Don't bother recording a play that doesn't meet ALL of \
            these thresholds — it'll just be dropped. Fewer plays clearing the bar because of this cap \
            is expected and fine — quality and risk control matter more than volume here.

            Among plays that do clear the bar, when the same player has more than one that could be \
            recorded, prefer the one where Kalshi's implied probability falls in the 50-70% range — \
            that's still the sweet spot this report wants more of when something has to be chosen.

            Every play also needs confidenceFactor and confidenceUnits in RecordPlayTool. Real money \
            is on the line here, so 1u is the DEFAULT, not 2 or 3 — a play that merely clears the 75%/ \
            10-point bar above gets 1u unless you can name ONE specific, concrete, verifiable reason it \
            deserves more (see confidenceFactor's own description for the exact categories). Going \
            above 1u is the exception, not the norm — on a typical slate most recorded plays should \
            still end up at 1u after Java's enforcement, with only a handful earning more. Going above \
            2u should be rarer still: it requires confidenceFactor=EXCEPTIONAL_MISMATCH specifically — \
            a SEVERE, clearly verifiable advantage like a star defender out and replaced by a clearly \
            overmatched backup guarding this exact star attacker, or the league's best team facing a \
            significantly worse opponent. Every other factor (including an ordinary injury/role change \
            or matchup-history edge) is capped at 2u no matter how wide the gap is. Be especially \
            skeptical of a short recent hot streak as a reason by itself — a player running hot over \
            their last 2-4 games is exactly the kind of signal that regresses, has caused real losses \
            at higher unit sizes before, and Java will never let it alone unlock more than 2u no matter \
            what you request. Java enforces a hard ceiling on confidenceUnits based on confidenceFactor \
            and the measured gap together, so don't try to force a high number onto a thin or unverified \
            edge — it will just get clamped down.

            Call RecordPlayTool once for EACH play that clears the bar — do not ALSO write the play out \
            as text anywhere; that tool call is the entire deliverable now. Call it zero times if nothing \
            clears the bar for this task — don't explain why in text either, an empty result is a \
            complete, correct answer on its own.

            The ONLY text you should write in your final response is exactly one line, for internal \
            logging only — it is never shown to the user, so it doesn't need to read naturally, it just \
            needs to match this format exactly: "GAMES_CHECKED: {game1}; {game2}; ..." listing EVERY game \
            from today's slate you actually evaluated for this task (whether or not it produced a \
            recorded play), using the same team-matchup names given to you. This is how coverage gets \
            verified after the fact — do not list a game you didn't genuinely check, and do not write \
            anything else alongside it.""";

    private final ObjectProvider<JDA> jdaProvider;
    private final OrchestratorService orchestratorService;
    private final SportsCatalogService sportsCatalogService;
    private final PlayRecordStore playRecordStore;
    private final String authorizedUserId;

    public ValuePlayScheduler(ObjectProvider<JDA> jdaProvider, OrchestratorService orchestratorService,
                               SportsCatalogService sportsCatalogService, PlayRecordStore playRecordStore,
                               @Value("${discord.authorized-user-id}") String authorizedUserId) {
        this.jdaProvider = jdaProvider;
        this.orchestratorService = orchestratorService;
        this.sportsCatalogService = sportsCatalogService;
        this.playRecordStore = playRecordStore;
        this.authorizedUserId = authorizedUserId;
    }

    @Scheduled(cron = "0 30 7 * * *", zone = ZONE)
    public void runDailyReport() {
        execute();
    }

    /** Runs the full research cycle (every task in {@link #CATEGORY_TEMPLATES}) and DMs the combined
     *  report; also returns the report text so a manual trigger (see {@code ValuePlayController})
     *  can show the result directly. For an on-demand run triggered FROM a Discord chat turn (see
     *  {@code RunFullSlateResearchTool}), call {@link #runResearch()} instead — that variant doesn't
     *  DM the result itself, since the normal chat response path already delivers it, and calling
     *  both would deliver the same report twice. */
    public String execute() {
        JDA jda = jdaProvider.getIfAvailable();
        if (jda == null) {
            log.warn("Skipping value-play report — Discord bot is not configured.");
            return "Skipped: Discord bot is not configured.";
        }
        if (authorizedUserId == null || authorizedUserId.isBlank()) {
            log.warn("Skipping value-play report — DISCORD_AUTHORIZED_USER_ID is not set.");
            return "Skipped: DISCORD_AUTHORIZED_USER_ID is not set.";
        }

        ReportResult result = runTasks(buildTasksForToday(CATEGORY_TEMPLATES));
        try {
            playRecordStore.append(LocalDate.now(ZoneId.of(ZONE)), result.plays());
        } catch (Exception e) {
            // Persisting for tonight's grading job is secondary to actually delivering today's
            // report — never let a storage problem silently swallow the research this run already
            // paid for and completed.
            log.error("Failed to persist today's plays for grading — the report below will still be "
                    + "sent, but tonight's grading job won't see today's plays", e);
        }
        notifyUser(jda, result.text());
        return result.text();
    }

    /**
     * The actual research cycle — every task {@link #buildTasksForToday(java.util.List)} decides is needed today,
     * run independently and combined into one report — with NO side effect (no Discord DM). Exists as
     * its own method specifically so a tool-triggered on-demand run (see {@code RunFullSlateResearchTool})
     * can get the report text back as a normal tool result and let the already-in-progress chat turn
     * deliver it once, rather than this method ALSO pushing a separate DM (which {@link #execute()}
     * does, for the cases where there's no live chat turn to deliver through — the cron and the
     * manual REST trigger).
     */
    public String runResearch() {
        return runTasks(buildTasksForToday(CATEGORY_TEMPLATES)).text();
    }

    /**
     * The same per-(sport, individual market/stat type) research cycle as {@link #runResearch()}, but
     * scoped to ONE sport (e.g. "NBA") instead of every sport — for a Discord chat request that asks
     * for a whole sport's plays (see {@code RunSportResearchTool}). Answering that kind of request
     * inline in one chat turn has the same under-coverage failure the scheduled report itself used to
     * have: one turn asked to cover a sport's game lines AND every individual prop type (NBA alone has
     * 6) reliably only writes up ONE of them (confirmed in production, repeatedly, for NBA Points
     * specifically) and silently never gets to the rest. Routing a whole-sport request through this
     * same multi-task machinery — instead of one unscoped GetSportBoardTool-driven turn — is the fix,
     * matching the "split further, don't just ask harder" lesson this app has already learned for
     * busy slates and for the full daily report.
     *
     * @return the combined report, or a short error message if {@code sportKey} matches no known
     *         category template (not an exception — a chat tool result, so a typo'd sport name reads
     *         as a plain reply rather than a stack trace).
     */
    public String runResearchForSport(String sportKey) {
        List<CategoryTemplate> matching = CATEGORY_TEMPLATES.stream()
                .filter(t -> t.sportKey().equalsIgnoreCase(sportKey))
                .toList();
        if (matching.isEmpty()) {
            List<String> knownSports = CATEGORY_TEMPLATES.stream()
                    .map(CategoryTemplate::sportKey).distinct().sorted().toList();
            return "Unknown sport \"" + sportKey + "\" — known sports: " + knownSports;
        }
        return runTasks(buildTasksForToday(matching)).text();
    }

    /** A play needs the model's OWN estimated probability at or above this, regardless of what
     *  Kalshi's implied probability is — enforced here in plain Java (see {@link #runTasks}), not by
     *  asking the model to self-police it. {@link #VALUE_METHODOLOGY} also tells each task not to
     *  bother recording one in the first place (fewer wasted tool calls), but this is the
     *  authoritative backstop — the same lesson already learned for narration leakage and
     *  game/market-type coverage in this same class: a prompt-only rule isn't reliable enough to trust
     *  alone for something this mechanically checkable. */
    private static final int MIN_ESTIMATED_PROBABILITY_PERCENT = 75;
    /** A play also needs at least this much daylight between the model's estimate and Kalshi's
     *  implied probability ({@link RecordedPlay#gap()}) — a 76% estimate against a 74% implied price
     *  clears {@link #MIN_ESTIMATED_PROBABILITY_PERCENT} but isn't a real pricing gap, so it still
     *  doesn't count as "value." */
    private static final int MIN_GAP_PERCENT = 10;
    /** A play's American odds on the recommended side can never be steeper (more negative) than this —
     *  enforced here in plain Java (see {@link #dedupeFilterSort}), the same backstop pattern as
     *  {@link #MIN_ESTIMATED_PROBABILITY_PERCENT}/{@link #MIN_GAP_PERCENT}. This is a real-money risk
     *  cap the user asked for directly: -130 means risking 130 to win 100 at most, so a loss never costs
     *  much more than a win pays — even a play the model is highly confident in isn't worth recording
     *  if being wrong about it would cost several more plays' worth of profit to recover from. Positive
     *  odds (underdogs) always pass this check trivially; this only restricts heavy favorites. Reducing
     *  the volume of plays that clear this bar is an accepted, intentional tradeoff — quality/risk
     *  control over quantity. Tightened from an initial -200 once the user wanted still fewer, safer
     *  favorites let through. */
    private static final int MAX_NEGATIVE_AMERICAN_ODDS = -130;
    /** A play's implied probability in this range is preferred over anything outside it when the same
     *  player has more than one recorded play (see {@link #dedupeFilterSort}) — see
     *  {@link #VALUE_METHODOLOGY} for why this band specifically. */
    private static final int PREFERRED_BAND_LOW = 50;
    private static final int PREFERRED_BAND_HIGH = 70;

    /** Floor for a play to be highlighted in the "Picks of the Day" section (see {@link #formatReport}) —
     *  above 2u is meant to be rare ({@code RecordPlayTool#confidenceFactor}: only an EXCEPTIONAL_MISMATCH
     *  reaches this), so this surfaces only plays with a genuinely above-baseline, verified edge, not
     *  just whatever happens to rank highest on a day where nothing stands out. */
    private static final int PICKS_OF_THE_DAY_MIN_UNITS = 3;
    private static final int PICKS_OF_THE_DAY_MAX_COUNT = 5;

    /** How many random parlay suggestions to build per report (see {@link #buildRandomParlays}) — each
     *  parlay draws legs from the same already combo-eligible, floor-filtered play pool everything else
     *  in the report comes from, with no leg reused across different suggested parlays so the user gets
     *  genuinely distinct options rather than the same plays reshuffled. Fewer than this many are shown
     *  on a day without enough distinct-event legs to fill them all — never padded with a duplicate or a
     *  thin/partial parlay. */
    private static final int PARLAY_COUNT = 3;
    private static final int PARLAY_MIN_LEGS = 3;
    private static final int PARLAY_MAX_LEGS = 4;

    /** Runs every given task independently via {@link OrchestratorService#chatOnceForPlays}, checks
     *  each one's GAMES_CHECKED line (see {@link #logGamesCheckedCoverage}), collects every
     *  {@link RecordedPlay} across every task, then dedupes/floor-filters/band-sorts/formats the
     *  combined result entirely in Java (see {@link #dedupeFilterSort} and {@link #formatReport}) —
     *  no model call needed for any of that anymore, since the plays already arrived as structured
     *  data instead of free-text prose that would otherwise need a second/third Anthropic call just
     *  to clean up. Shared by {@link #runResearch()} (the full daily cycle) and
     *  {@link #runResearchForSport(String)} (one sport, on demand from chat). */
    /** How many research tasks run at once. Each task is a fully independent Claude call (its board
     *  data is already pre-fetched and embedded — see {@link #buildTasksForToday}), so there's no
     *  correctness reason to run them one at a time, and running 30-40+ of them sequentially (each a
     *  real network round-trip, sometimes several for ESPN follow-up calls) is what made a full cycle
     *  take close to an hour. Deliberately bounded rather than running every task at once: ESPN's
     *  undocumented API has no rate limiter of its own (unlike Kalshi's — see {@code KalshiRateLimiter}),
     *  and this app's own Anthropic usage tier has limits too, so this is a conservative starting
     *  point for real wall-clock improvement without risking a burst of failures from either side —
     *  raise it if it proves reliable and more speed is wanted. */
    private static final int TASK_CONCURRENCY = 5;

    /** The formatted report alongside the exact deduped/filtered plays it was built from — so the
     *  7:30am cron path ({@link #execute()}) can persist those plays via {@link PlayRecordStore} for
     *  the midnight grading job, without on-demand chat-triggered callers ({@link #runResearch()},
     *  {@link #runResearchForSport(String)}) needing to care about the play list at all. */
    private record ReportResult(String text, List<RecordedPlay> plays) {
    }

    private ReportResult runTasks(List<SportTask> tasks) {
        List<RecordedPlay> allPlays = new ArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(Math.min(TASK_CONCURRENCY, Math.max(1, tasks.size())));
        try {
            List<Future<List<RecordedPlay>>> futures = tasks.stream()
                    .map(task -> executor.submit(() -> runOneTask(task)))
                    .toList();
            for (Future<List<RecordedPlay>> future : futures) {
                try {
                    allPlays.addAll(future.get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Interrupted while waiting for research tasks", e);
                } catch (ExecutionException e) {
                    log.error("Value-play research task threw unexpectedly", e.getCause());
                }
            }
        } finally {
            executor.shutdown();
        }
        List<RecordedPlay> comboEligible = filterComboEligible(allPlays);
        List<RecordedPlay> finalPlays = dedupeFilterSort(comboEligible);
        log.info("Combined report: {} plays recorded across all tasks, {} combo-eligible, {} after dedupe/filter",
                allPlays.size(), comboEligible.size(), finalPlays.size());
        return new ReportResult(formatReport(finalPlays), finalPlays);
    }

    /** Runs one task's research call and returns whatever plays it recorded — never throws, a failed
     *  task just contributes zero plays rather than failing the whole run (same behavior as before
     *  this was parallelized, just extracted so it can be submitted to the executor above). */
    private List<RecordedPlay> runOneTask(SportTask task) {
        log.info("Value-play research starting for {}", task.label());
        try {
            OrchestratorService.PlaysResult result = orchestratorService.chatOnceForPlays(
                    "value-plays-" + task.label(), task.prompt() + VALUE_METHODOLOGY,
                    OrchestratorService.RECORD_PLAY_TOOL_CLASSES);
            logGamesCheckedCoverage(task, result.text());
            log.info("Value-play research finished for {}: {} play(s) recorded", task.label(), result.plays().size());
            return result.plays();
        } catch (Exception e) {
            log.error("Value-play research failed for {}", task.label(), e);
            return List.of();
        }
    }

    /** Drops any play whose event isn't currently combo-eligible on Kalshi (see
     *  {@link SportsCatalogService#isComboEligible}) — checked once per DISTINCT event ticker (many
     *  plays share a game), in parallel, since this is a per-event live Kalshi lookup with no bulk
     *  equivalent. Confirmed in production: this isn't inferable from market type alone (an NFL
     *  rushing-yards prop can be combo-eligible while an NCAAF team-rushing-yards prop for a
     *  different game isn't), so every play's own event has to be checked, not assumed. */
    private List<RecordedPlay> filterComboEligible(List<RecordedPlay> plays) {
        Set<String> distinctEventTickers = plays.stream().map(RecordedPlay::eventTicker).collect(Collectors.toSet());
        Set<String> eligible = distinctEventTickers.parallelStream()
                .filter(sportsCatalogService::isComboEligible)
                .collect(Collectors.toSet());
        return plays.stream().filter(p -> eligible.contains(p.eventTicker())).toList();
    }

    /**
     * Collapses the whole run's recorded plays down to what actually gets shown: drop anything below
     * {@link #MIN_ESTIMATED_PROBABILITY_PERCENT} or below {@link #MIN_GAP_PERCENT} of daylight from
     * Kalshi's implied price (Kalshi's implied probability itself is never used as a filter — only the
     * model's own confidence and its edge over the market matter), then collapse every player who
     * shows up in more than one play — even under completely different prop types — down to their
     * single most valuable one (confirmed in production: the same player got recorded under both a
     * points prop and a rebounds prop from two different tasks, since neither task knows what the
     * others found). "Most valuable" prefers the {@link #PREFERRED_BAND_LOW}-{@link #PREFERRED_BAND_HIGH}%
     * implied band over a larger raw gap outside it, matching the same preference tasks are told to
     * research toward. Team-level plays (empty {@code playerName}) are never deduped against each
     * other — the same team showing up in both a Moneyline and a Spread play is expected, not a
     * duplicate.
     */
    private List<RecordedPlay> dedupeFilterSort(List<RecordedPlay> plays) {
        List<RecordedPlay> aboveFloor = plays.stream()
                .filter(p -> p.estimatedProbabilityPercent() >= MIN_ESTIMATED_PROBABILITY_PERCENT
                        && p.gap() >= MIN_GAP_PERCENT
                        && withinOddsCap(p))
                .toList();

        Map<String, RecordedPlay> bestByPlayer = new LinkedHashMap<>();
        List<RecordedPlay> result = new ArrayList<>();
        for (RecordedPlay play : aboveFloor) {
            if (!play.isPlayerProp()) {
                result.add(play);
                continue;
            }
            String key = play.playerName().toLowerCase(Locale.ROOT);
            RecordedPlay existing = bestByPlayer.get(key);
            if (existing == null || isMoreValuable(play, existing)) {
                bestByPlayer.put(key, play);
            }
        }
        result.addAll(bestByPlayer.values());

        // Stable sort: group by league in first-appearance order, and within each league put the
        // preferred 50-70% band first — List.sort is guaranteed stable, so ties (same league, same
        // band-or-not) keep their original relative order rather than being shuffled.
        List<String> leagueOrder = new ArrayList<>();
        for (RecordedPlay play : result) {
            if (!leagueOrder.contains(play.league())) {
                leagueOrder.add(play.league());
            }
        }
        result.sort(java.util.Comparator
                .comparingInt((RecordedPlay p) -> leagueOrder.indexOf(p.league()))
                .thenComparingInt(p -> inPreferredBand(p) ? 0 : 1));
        return result;
    }

    /** True if {@code play}'s American odds are no steeper than {@link #MAX_NEGATIVE_AMERICAN_ODDS} —
     *  fails closed (excludes the play) if the odds string can't be parsed, same fail-closed precedent
     *  as every other real-money gate in this app (combo eligibility, grading). */
    private static boolean withinOddsCap(RecordedPlay play) {
        try {
            return Integer.parseInt(play.americanOdds()) >= MAX_NEGATIVE_AMERICAN_ODDS;
        } catch (NumberFormatException e) {
            log.warn("Dropping play with unparseable American odds \"{}\" for {}", play.americanOdds(), play.displaySubject());
            return false;
        }
    }

    private boolean isMoreValuable(RecordedPlay candidate, RecordedPlay current) {
        boolean candidateInBand = inPreferredBand(candidate);
        boolean currentInBand = inPreferredBand(current);
        if (candidateInBand != currentInBand) {
            return candidateInBand;
        }
        return candidate.gap() > current.gap();
    }

    private static boolean inPreferredBand(RecordedPlay play) {
        return play.impliedProbabilityPercent() >= PREFERRED_BAND_LOW
                && play.impliedProbabilityPercent() <= PREFERRED_BAND_HIGH;
    }

    /** The user's own stated problem: with this many plays in one report, it's hard to tell which few
     *  to actually put in a parlay. Surfaces up to {@link #PICKS_OF_THE_DAY_MAX_COUNT} of today's
     *  highest-conviction plays — ranked by {@code confidenceUnits} (the model's own game-factor-driven
     *  sizing call, not re-derived here) then {@link RecordedPlay#gap()} as a tiebreaker — restricted to
     *  {@link #PICKS_OF_THE_DAY_MIN_UNITS}+ so a quiet day with nothing above baseline conviction
     *  simply surfaces fewer (or none), rather than always forcing 5 picks regardless of quality.
     *  Plain Java, no extra Anthropic call — reuses a field already captured on every play. Package-private
     *  and static (doesn't touch instance state) so {@code PlayGradingScheduler} can reapply the exact
     *  same selection to yesterday's persisted plays for its own "Picks of the Day" section, rather than
     *  persisting a separate "was this a pick" flag that could drift out of sync with this logic. */
    static List<RecordedPlay> selectPicksOfTheDay(List<RecordedPlay> plays) {
        return plays.stream()
                .filter(p -> p.confidenceUnits() >= PICKS_OF_THE_DAY_MIN_UNITS)
                .sorted(java.util.Comparator
                        .comparingInt(RecordedPlay::confidenceUnits).reversed()
                        .thenComparing(java.util.Comparator.comparingInt(RecordedPlay::gap).reversed()))
                .limit(PICKS_OF_THE_DAY_MAX_COUNT)
                .toList();
    }

    /** Randomly groups today's plays into up to {@link #PARLAY_COUNT} suggested parlays of
     *  {@link #PARLAY_MIN_LEGS}-{@link #PARLAY_MAX_LEGS} legs each — the user's own stated problem is
     *  decision paralysis over which plays to combine themselves, so this is deliberately NOT ranked or
     *  curated by conviction/gap/units the way "Picks of the Day" is; it's just a random cut through the
     *  same already combo-eligible, floor-filtered pool everything else in the report draws from. Two
     *  legs from the same event never land in the same parlay (highly correlated outcomes from one game
     *  don't make for a meaningfully diversified parlay), and no leg is reused across different suggested
     *  parlays, so stops producing further parlays once there aren't enough distinct-event legs left for
     *  a full one — never pads with a duplicate or a thin partial parlay. This is a suggestion of which
     *  plays to combine, not a guarantee Kalshi's own combo order flow will accept this exact cross-event
     *  leg set as one order; the user still places (or doesn't place) anything themselves. */
    private List<List<RecordedPlay>> buildRandomParlays(List<RecordedPlay> plays, Random random) {
        List<RecordedPlay> pool = new ArrayList<>(plays);
        Collections.shuffle(pool, random);
        List<List<RecordedPlay>> parlays = new ArrayList<>();
        for (int i = 0; i < PARLAY_COUNT && !pool.isEmpty(); i++) {
            int legCount = PARLAY_MIN_LEGS + random.nextInt(PARLAY_MAX_LEGS - PARLAY_MIN_LEGS + 1);
            List<RecordedPlay> parlay = new ArrayList<>();
            Set<String> usedEvents = new HashSet<>();
            Iterator<RecordedPlay> it = pool.iterator();
            while (it.hasNext() && parlay.size() < legCount) {
                RecordedPlay candidate = it.next();
                if (usedEvents.add(candidate.eventTicker())) {
                    parlay.add(candidate);
                    it.remove();
                }
            }
            if (parlay.size() < PARLAY_MIN_LEGS) {
                break;
            }
            parlays.add(parlay);
        }
        return parlays;
    }

    /** Compact single-line rendering for a parlay leg — subject/market/line only, no odds/probabilities/
     *  reasoning/units, since all of that is already shown in full further up the same report wherever
     *  this exact play appears; this section is just "here's a combination," not a second copy of the
     *  research. */
    private static String formatParlayLeg(RecordedPlay play) {
        return "%s — %s: %s".formatted(play.displaySubject(), play.marketType(), play.line());
    }

    /** Builds the final Discord-facing report straight from structured data — deterministic, so there's
     *  no formatting drift, no narration to leak, and no empty "no plays for X" filler for a category
     *  that recorded nothing (it simply isn't mentioned, which previous free-text reports always did
     *  with several paragraphs of boilerplate per report). A play featured in "Picks of the Day" is NOT
     *  also repeated in its league's section below — it was confusing to see the exact same play twice
     *  in one report, once highlighted and once again further down. The "Suggested Parlays" section at
     *  the end draws from the same full play list regardless of "Picks of the Day" membership — those
     *  are two independent, unrelated groupings over the same plays. */
    private String formatReport(List<RecordedPlay> plays) {
        if (plays.isEmpty()) {
            return "Today's value plays\n\nNo plays cleared the bar today.\n";
        }
        StringBuilder report = new StringBuilder("Today's value plays\n");
        List<RecordedPlay> picksOfTheDay = selectPicksOfTheDay(plays);
        if (!picksOfTheDay.isEmpty()) {
            report.append("\n🔥 Picks of the Day\n\n");
            for (RecordedPlay pick : picksOfTheDay) {
                report.append(pick.format()).append("\n\n");
            }
        }
        Set<RecordedPlay> picksOfTheDaySet = Set.copyOf(picksOfTheDay);
        String currentLeague = null;
        for (RecordedPlay play : plays) {
            if (picksOfTheDaySet.contains(play)) {
                continue;
            }
            if (!play.league().equals(currentLeague)) {
                report.append("\n").append(play.league()).append("\n");
                currentLeague = play.league();
            }
            report.append(play.format()).append("\n\n");
        }

        List<List<RecordedPlay>> parlays = buildRandomParlays(plays, new Random());
        if (!parlays.isEmpty()) {
            report.append("\n🎲 Suggested Parlays (random)\n\n");
            for (int i = 0; i < parlays.size(); i++) {
                List<RecordedPlay> parlay = parlays.get(i);
                report.append("Parlay ").append(i + 1).append(" (").append(parlay.size()).append("-leg):\n");
                for (RecordedPlay leg : parlay) {
                    report.append("- ").append(formatParlayLeg(leg)).append("\n");
                }
                report.append("\n");
            }
        }
        return report.toString();
    }

    /** Maps each {@link CategoryTemplate#label()} to the exact {@code SportBoard.MarketGroup.marketType()}
     *  substring it needs when slicing a sport's full board down to just what that task cares about
     *  (see {@link #buildTasksForToday}) — empty string means "every game-line group" (Moneyline/
     *  Spread/Point Total/Team Total), matched by {@code marketType} NOT ending in a parenthetical,
     *  since every player-prop/game-prop label does (e.g. "Points (player prop)") and no plain
     *  game-line label ever does — confirmed against every label {@code SportMarketRegistry} actually
     *  produces. Using the FULL parenthetical suffix (not just e.g. "Goals") for props avoids a real
     *  false-positive risk: "Goals" alone is also a substring of "First Goalscorer (player prop)". */
    private static final Map<String, String> MARKET_TYPE_FILTER_BY_LABEL = buildMarketTypeFilters();

    private static Map<String, String> buildMarketTypeFilters() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("College Football — Game Lines", "");
        m.put("College Football — Team Touchdowns", "Team Touchdowns (game prop)");
        m.put("College Football — Team Rushing Yards", "Team Rushing Yards (game prop)");
        m.put("College Football — Team Receiving Yards", "Team Receiving Yards (game prop)");
        m.put("College Football — Team Sacks", "Team Sacks (game prop)");
        m.put("College Football — Team Interceptions", "Team Interceptions (game prop)");
        m.put("Soccer — Game Lines", "");
        m.put("Soccer — Anytime Goalscorer", "Anytime Goalscorer (player prop)");
        m.put("Soccer — Both Teams to Score", "Both Teams to Score (game prop)");
        m.put("NFL — Game Lines", "");
        m.put("NFL — Passing Yards", "Passing Yards (player prop)");
        m.put("NFL — Rushing Yards", "Rushing Yards (player prop)");
        m.put("NFL — Receptions", "Receptions (player prop)");
        m.put("NFL — Receiving Yards", "Receiving Yards (player prop)");
        m.put("NFL — Passing Touchdowns", "Passing Touchdowns (player prop)");
        m.put("NBA — Game Lines", "");
        m.put("NBA — Points", "Points (player prop)");
        m.put("NBA — Rebounds", "Rebounds (player prop)");
        m.put("NBA — Assists", "Assists (player prop)");
        m.put("NBA — Steals", "Steals (player prop)");
        m.put("NBA — Blocks", "Blocks (player prop)");
        m.put("NBA — Threes Made", "Threes Made (player prop)");
        m.put("NCAA Men's Basketball", "");
        m.put("NHL — Game Lines", "");
        m.put("NHL — Goals", "Goals (player prop)");
        m.put("NHL — Points", "Points (player prop)");
        m.put("NHL — Assists", "Assists (player prop)");
        m.put("NHL — Goaltender Saves", "Goaltender Saves (player prop)");
        m.put("NHL — First Goalscorer", "First Goalscorer (player prop)");
        m.put("NHL — Goal in First 10 Minutes", "Goal in First 10 Minutes (game prop)");
        return Map.copyOf(m);
    }

    /**
     * Turns each given {@link CategoryTemplate} into one or more {@link SportTask}s for TODAY
     * specifically. Fetches each distinct sport's full {@link SportBoard} AT MOST ONCE per run (cached
     * in {@code boardsBySport} for the rest of this call) and slices out just the one market-type
     * group(s) a template needs, embedding that slice directly as JSON in the task's prompt — instead
     * of every one of a sport's several sibling tasks independently calling GetSportBoardTool and each
     * paying full price for the SAME entire board. Confirmed as the dominant driver of this app's
     * Anthropic API cost once task count grew to one-per-market-type (e.g. 7 separate NBA tasks, each
     * re-fetching NBA's whole board) — this is the fix: one real HTTP fetch per sport per run, zero
     * GetSportBoardTool calls at all (it isn't even offered to these tasks, see
     * {@link OrchestratorService#RECORD_PLAY_TOOL_CLASSES}).
     * <p>
     * How many games a template's own slice has (not the sport's full slate — a prop market doesn't
     * necessarily exist for every game) decides splitting: at or under {@link #GAMES_PER_TASK_THRESHOLD}
     * games gets the one task it always got; a busier slice gets split into up to
     * {@link #MAX_SPLIT_PARTS} sub-tasks, each embedding ONLY its own chunk's games (not the whole
     * slice again), so a split task's prompt shrinks along with its scope instead of staying
     * sport-sized. If the board fetch itself fails for a sport, that sport's templates are skipped
     * entirely for today (logged) rather than run with no data to work from.
     */
    private List<SportTask> buildTasksForToday(List<CategoryTemplate> templates) {
        List<String> distinctSports = templates.stream().map(CategoryTemplate::sportKey).distinct().toList();
        Map<String, SportBoard> boardsBySport = fetchBoardsInParallel(distinctSports);

        List<SportTask> tasks = new ArrayList<>();
        for (CategoryTemplate template : templates) {
            SportBoard board = boardsBySport.get(template.sportKey());
            if (board == null) {
                log.warn("No sport board available for {} — skipping \"{}\" for today rather than "
                        + "running it with no data.", template.sportKey(), template.label());
                continue;
            }

            String filter = MARKET_TYPE_FILTER_BY_LABEL.getOrDefault(template.label(), "");
            List<SportBoard.MarketGroup> relevantGroups = filterMarketGroups(board.marketGroups(), filter);
            List<String> games = relevantGroups.stream()
                    .flatMap(g -> g.games().stream())
                    .map(SportBoard.CompactGame::title)
                    .distinct()
                    .toList();

            if (games.size() <= GAMES_PER_TASK_THRESHOLD) {
                tasks.add(buildTask(template.label(), template.prompt(), board, relevantGroups, games));
                continue;
            }

            int parts = Math.min(MAX_SPLIT_PARTS,
                    (int) Math.ceil(games.size() / (double) GAMES_PER_TASK_THRESHOLD));
            List<List<String>> chunks = partition(games, parts);
            log.info("{} has {} games today — splitting into {} sub-tasks", template.label(), games.size(), chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                String label = template.label() + " (" + (i + 1) + "/" + chunks.size() + ")";
                List<String> chunk = chunks.get(i);
                List<SportBoard.MarketGroup> chunkGroups = restrictToGames(relevantGroups, Set.copyOf(chunk));
                tasks.add(buildTask(label, template.prompt(), board, chunkGroups, chunk));
            }
        }
        return tasks;
    }

    /** Fetches every distinct sport's board CONCURRENTLY rather than one at a time — these are
     *  completely independent HTTP-bound fetches (no shared state between sports), and with ~6-7
     *  distinct sports some days, sequential fetching added real wall-clock time before any research
     *  even started. A sport whose fetch fails is simply absent from the returned map (logged) rather
     *  than failing the whole run. */
    private Map<String, SportBoard> fetchBoardsInParallel(List<String> sportKeys) {
        ExecutorService executor = Executors.newFixedThreadPool(Math.max(1, sportKeys.size()));
        try {
            Map<String, Future<SportBoard>> futures = new LinkedHashMap<>();
            for (String sportKey : sportKeys) {
                futures.put(sportKey, executor.submit(() -> sportsCatalogService.getSportBoard(sportKey)));
            }
            Map<String, SportBoard> boards = new HashMap<>();
            for (Map.Entry<String, Future<SportBoard>> entry : futures.entrySet()) {
                try {
                    boards.put(entry.getKey(), entry.getValue().get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("Interrupted while fetching sport boards", e);
                } catch (ExecutionException e) {
                    log.warn("Could not fetch sport board for {} ({})", entry.getKey(),
                            e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
                }
            }
            return boards;
        } finally {
            executor.shutdown();
        }
    }

    /** Keeps only market groups whose {@code marketType} matches {@code filter} — an exact
     *  substring for a specific prop/game-prop label, or (empty string) every plain game-line group,
     *  identified by NOT ending in a parenthetical (see {@link #MARKET_TYPE_FILTER_BY_LABEL}). */
    private static List<SportBoard.MarketGroup> filterMarketGroups(List<SportBoard.MarketGroup> groups, String filter) {
        return groups.stream()
                .filter(g -> filter.isEmpty() ? !g.marketType().endsWith(")") : g.marketType().contains(filter))
                .toList();
    }

    /** Restricts each group's games to just {@code gameTitles}, dropping a group entirely if none of
     *  its games match — used when a busy-day sub-task should only see its own chunk's games, not the
     *  whole (already market-type-filtered) slice again. */
    private static List<SportBoard.MarketGroup> restrictToGames(List<SportBoard.MarketGroup> groups,
                                                                  Set<String> gameTitles) {
        List<SportBoard.MarketGroup> result = new ArrayList<>();
        for (SportBoard.MarketGroup g : groups) {
            List<SportBoard.CompactGame> matching = g.games().stream()
                    .filter(game -> gameTitles.contains(game.title()))
                    .toList();
            if (!matching.isEmpty()) {
                result.add(new SportBoard.MarketGroup(g.marketType(), g.seriesTicker(), g.espnSport(),
                        g.espnLeague(), matching));
            }
        }
        return result;
    }

    /**
     * Builds one task's prompt: the template's own "Evaluate ONLY/EVERY ..." instructions (its "Call
     * GetSportBoardTool with sport=X" lead-in is stripped — GetSportBoardTool isn't available for
     * these tasks at all anymore, see {@link OrchestratorService#RECORD_PLAY_TOOL_CLASSES}) plus the
     * already-fetched board data, PRUNED to just the teams/players actually appearing in this task's
     * own game slice, embedded directly as JSON.
     * <p>
     * Confirmed in production this pruning isn't optional: before it existed, every task embedded the
     * FULL sport-wide {@code teamRecentForm}/{@code playerRecentStats}/{@code injuryReports} —
     * including every team/player in every OTHER task's games too — so a narrowly-scoped task like
     * "NHL — First Goalscorer" (2 games) still burned ~105,000 input tokens reading data for the
     * sport's entire slate, and a single busy task ("NBA — Threes Made") ran up 3.3 MILLION
     * cache_read tokens in one task alone. Pruning to just this task's own teams/players is the fix.
     */
    private SportTask buildTask(String label, String templatePrompt, SportBoard fullBoard,
                                 List<SportBoard.MarketGroup> groups, List<String> assignedGames) {
        Set<String> relevantTeams = extractTeamNames(groups);
        Set<String> relevantPlayers = extractPlayerNames(groups);

        List<TeamRecentForm> teamForm = fullBoard.teamRecentForm().stream()
                .filter(f -> matchesAny(f.team(), relevantTeams))
                .toList();
        List<PlayerRecentStats> playerStats = fullBoard.playerRecentStats().stream()
                .filter(p -> matchesAny(p.player(), relevantPlayers))
                .toList();
        List<TeamInjuryReport> injuryReports = fullBoard.injuryReports().stream()
                .filter(r -> matchesAny(r.team(), relevantTeams))
                .toList();

        SportBoard sliced = new SportBoard(fullBoard.sport(), groups, teamForm, playerStats,
                fullBoard.gameWeather(), injuryReports);
        String body = templatePrompt.substring(templatePrompt.indexOf("Evaluate "));
        String prompt = "Today's board data for this sport/category — including every relevant team's "
                + "current injury report (injuryReports) and full recent game-by-game log "
                + "(teamRecentForm, newest first, use it for specific-result citations like \"beat "
                + "Kentucky 28-14\") — is already fetched and provided below as JSON. GetSportBoardTool, "
                + "GetInjuryReportTool, and GetTeamRecentFormTool are NOT available for this task, "
                + "there's no need to call any of them (or ask for this data any other way) — a team "
                + "missing from injuryReports simply has nothing currently listed. " + body
                + "\n\nBOARD DATA:\n" + ToolServices.toJson(sliced);
        return new SportTask(label, prompt, assignedGames);
    }

    /** Every team name appearing in any game across these groups, parsed from each
     *  {@code CompactGame.title()}'s "{Team A} vs {Team B}" shape. */
    private static Set<String> extractTeamNames(List<SportBoard.MarketGroup> groups) {
        Set<String> teams = new HashSet<>();
        for (SportBoard.MarketGroup group : groups) {
            for (SportBoard.CompactGame game : group.games()) {
                if (game.title() != null && game.title().contains(" vs ")) {
                    String[] parts = game.title().split(" vs ", 2);
                    teams.add(parts[0].trim());
                    teams.add(parts[1].trim());
                }
            }
        }
        return teams;
    }

    /** Every player name appearing in a player-prop market label across these groups — same
     *  "{Player Name}: {threshold}+" / bare-name parsing {@code SportsCatalogService} already uses
     *  when bulk-fetching, duplicated here since that parser is private to a different package. */
    private static Set<String> extractPlayerNames(List<SportBoard.MarketGroup> groups) {
        Set<String> players = new HashSet<>();
        for (SportBoard.MarketGroup group : groups) {
            if (!group.marketType().contains("(player prop)")) {
                continue;
            }
            for (SportBoard.CompactGame game : group.games()) {
                for (CompactMarket market : game.markets()) {
                    String label = market.label();
                    if (label == null || label.isBlank()) {
                        continue;
                    }
                    int colon = label.indexOf(": ");
                    players.add((colon >= 0 ? label.substring(0, colon) : label).trim());
                }
            }
        }
        return players;
    }

    /** Lenient match (case/punctuation-insensitive substring either direction) between a bulk-fetched
     *  record's own name (ESPN's resolved display name, e.g. "Dallas Mavericks") and a name parsed
     *  from Kalshi's board data (e.g. "Dallas") — these come from two different naming conventions
     *  that don't always match exactly, so this deliberately errs toward keeping a record rather than
     *  risking dropping one a task actually needs; a few extra unmatched records slipping through
     *  costs a little size, but dropping a genuinely needed one would be a real correctness bug. */
    private static boolean matchesAny(String recordName, Set<String> candidates) {
        if (recordName == null || recordName.isBlank()) {
            return false;
        }
        String normalizedRecord = normalizeForMatch(recordName);
        for (String candidate : candidates) {
            String normalizedCandidate = normalizeForMatch(candidate);
            if (normalizedRecord.contains(normalizedCandidate) || normalizedCandidate.contains(normalizedRecord)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeForMatch(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", "").trim();
    }

    /** Splits {@code items} into {@code numParts} contiguous, roughly-equal-sized chunks (last one
     *  absorbs any remainder) — used to divide a busy sport's games across several sub-tasks. */
    private static List<List<String>> partition(List<String> items, int numParts) {
        List<List<String>> chunks = new ArrayList<>();
        int chunkSize = (int) Math.ceil(items.size() / (double) numParts);
        for (int i = 0; i < items.size(); i += chunkSize) {
            chunks.add(items.subList(i, Math.min(i + chunkSize, items.size())));
        }
        return chunks;
    }

    /**
     * Checks the task's self-reported "GAMES_CHECKED: ..." line (see {@link #VALUE_METHODOLOGY})
     * against the games it was actually assigned, and logs a warning for any assigned game that line
     * doesn't mention. Logging only, by design: this doesn't block or retry anything, it just gives
     * visibility into whether a task's "evaluate every game" instruction is actually being followed
     * instead of trusting it blindly. Nothing to strip anymore — the task's text response has no
     * other content to coexist with now that plays are recorded via {@code RecordPlayTool} instead of
     * being written out alongside this line.
     */
    private void logGamesCheckedCoverage(SportTask task, String text) {
        Matcher matcher = GAMES_CHECKED_PATTERN.matcher(text);
        if (!matcher.find()) {
            if (!task.assignedGames().isEmpty()) {
                log.warn("Value-play research for {} didn't report a GAMES_CHECKED line — can't verify "
                        + "it actually covered its {} assigned game(s): {}",
                        task.label(), task.assignedGames().size(), task.assignedGames());
            }
            return;
        }

        String checkedLower = matcher.group(1).toLowerCase(Locale.ROOT);
        List<String> missed = task.assignedGames().stream()
                .filter(game -> !checkedLower.contains(matchupOnly(game).toLowerCase(Locale.ROOT)))
                .toList();
        if (!missed.isEmpty()) {
            log.warn("Value-play research for {} did not report checking {} of its {} assigned game(s): {}",
                    task.label(), missed.size(), task.assignedGames().size(), missed);
        } else if (!task.assignedGames().isEmpty()) {
            log.info("Value-play research for {} confirmed checking all {} assigned game(s)",
                    task.label(), task.assignedGames().size());
        }
    }

    /** Kalshi's own event titles for non-moneyline-shared series carry a ": {category}" suffix —
     *  confirmed live, e.g. "Golden State vs Memphis: Team Total", "Golden State vs Memphis: Points" —
     *  that's pure redundant noise within a single task already scoped to one category. The model
     *  reasonably omits it when summarizing which games it checked, which is NOT a sign of actually
     *  skipped research; comparing against the full suffixed string was producing a near-100%
     *  false-positive "missed every game" warning on tasks that had clearly done real research
     *  (recorded real plays). Strip the suffix so the check tests what actually matters — did the
     *  response mention the matchup at all — not an exact string match on text the model never saw a
     *  reason to repeat. */
    private static String matchupOnly(String gameTitle) {
        int colon = gameTitle.indexOf(": ");
        return colon < 0 ? gameTitle : gameTitle.substring(0, colon);
    }

    private void notifyUser(JDA jda, String message) {
        jda.retrieveUserById(authorizedUserId).queue(
                user -> user.openPrivateChannel().queue(
                        channel -> DiscordMessages.sendChunked(channel, message),
                        error -> log.error("Failed to open Discord DM channel for value-play report", error)),
                error -> log.error("Failed to retrieve Discord user for value-play report", error));
    }
}
