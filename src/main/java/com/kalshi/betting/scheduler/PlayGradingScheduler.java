package com.kalshi.betting.scheduler;

import com.kalshi.betting.discord.DiscordMessages;
import com.kalshi.betting.orchestrator.RecordedPlay;
import com.kalshi.betting.service.PlayGradingService;
import com.kalshi.betting.service.PlayOutcome;
import com.kalshi.betting.service.PlayRecordStore;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Runs at midnight, after {@code ValuePlayScheduler}'s 7:30am report has had all day for its games
 * to finish — grades every still-PENDING play against Kalshi's real settlement result
 * ({@code PlayGradingService}) and DMs a green/red record of yesterday's plays. Pure Java end to
 * end, no Anthropic API call: everything it needs (which plays were recommended, what actually
 * happened) already lives in {@link PlayRecordStore} and on Kalshi itself.
 */
@Component
public class PlayGradingScheduler {

    private static final Logger log = LoggerFactory.getLogger(PlayGradingScheduler.class);
    private static final String ZONE = "America/Chicago";

    private final ObjectProvider<JDA> jdaProvider;
    private final PlayRecordStore playRecordStore;
    private final PlayGradingService playGradingService;
    private final String authorizedUserId;

    public PlayGradingScheduler(ObjectProvider<JDA> jdaProvider, PlayRecordStore playRecordStore,
                                 PlayGradingService playGradingService,
                                 @Value("${discord.authorized-user-id}") String authorizedUserId) {
        this.jdaProvider = jdaProvider;
        this.playRecordStore = playRecordStore;
        this.playGradingService = playGradingService;
        this.authorizedUserId = authorizedUserId;
    }

    @Scheduled(cron = "0 0 0 * * *", zone = ZONE)
    public void runNightlyGrading() {
        execute();
    }

    /** Grades every PENDING play, persists the updated statuses, DMs the report, and returns the
     *  report text — same shape as {@code ValuePlayScheduler#execute()}, so a manual trigger can show
     *  the result directly without waiting for midnight. */
    public String execute() {
        JDA jda = jdaProvider.getIfAvailable();
        if (jda == null) {
            log.warn("Skipping play-grading report — Discord bot is not configured.");
            return "Skipped: Discord bot is not configured.";
        }
        if (authorizedUserId == null || authorizedUserId.isBlank()) {
            log.warn("Skipping play-grading report — DISCORD_AUTHORIZED_USER_ID is not set.");
            return "Skipped: DISCORD_AUTHORIZED_USER_ID is not set.";
        }

        List<PlayOutcome> all;
        try {
            all = playRecordStore.loadAll();
        } catch (Exception e) {
            // Deliberately do NOT fall back to an empty list here and carry on — that's exactly the
            // bug that once erased a full day's plays (grading "graded" an empty list, then saved it
            // right back over the real file). Fail the run loudly instead; nothing gets touched.
            log.error("Failed to load play-outcome store — aborting this grading run without touching the file", e);
            String message = "Grading failed: could not read the persisted plays (see server logs). "
                    + "Nothing was graded or overwritten this run.";
            notifyUser(jda, message);
            return message;
        }
        List<PlayOutcome> graded = new ArrayList<>(all.size());
        List<PlayOutcome> newlyResolvedFromEarlierDays = new ArrayList<>();
        LocalDate yesterday = LocalDate.now(ZoneId.of(ZONE)).minusDays(1);

        for (PlayOutcome outcome : all) {
            if (!PlayOutcome.PENDING.equals(outcome.status())) {
                graded.add(outcome);
                continue;
            }
            String newStatus = playGradingService.grade(outcome.play());
            PlayOutcome updated = outcome.withStatus(newStatus);
            graded.add(updated);
            if (!newStatus.equals(PlayOutcome.PENDING) && outcome.datePosted().isBefore(yesterday)) {
                newlyResolvedFromEarlierDays.add(updated);
            }
        }
        playRecordStore.saveAll(graded);

        String message = formatGradingReport(graded, yesterday, newlyResolvedFromEarlierDays);
        notifyUser(jda, message);
        return message;
    }

    private String formatGradingReport(List<PlayOutcome> all, LocalDate yesterday,
                                        List<PlayOutcome> newlyResolvedFromEarlierDays) {
        List<PlayOutcome> yesterdaysPlays = all.stream()
                .filter(o -> o.datePosted().equals(yesterday))
                .toList();

        StringBuilder sb = new StringBuilder();
        if (yesterdaysPlays.isEmpty()) {
            sb.append("No plays were recorded yesterday (").append(yesterday).append(").");
        } else {
            long green = yesterdaysPlays.stream().filter(o -> PlayOutcome.GREEN.equals(o.status())).count();
            long red = yesterdaysPlays.stream().filter(o -> PlayOutcome.RED.equals(o.status())).count();
            long pending = yesterdaysPlays.stream().filter(o -> PlayOutcome.PENDING.equals(o.status())).count();
            long decided = green + red;
            String winPct = decided == 0 ? "n/a" : String.valueOf(Math.round(100.0 * green / decided));
            sb.append("Yesterday's Plays (").append(yesterday).append("): ")
                    .append(green).append("-").append(red);
            if (decided > 0) {
                sb.append(" (").append(winPct).append("%)");
            }
            if (pending > 0) {
                sb.append(" — ").append(pending).append(" still pending settlement");
            }
            sb.append("\n").append(formatTotalProfit(yesterdaysPlays));
            sb.append("\n\n");

            Map<RecordedPlay, PlayOutcome> outcomeByPlay = yesterdaysPlays.stream()
                    .collect(Collectors.toMap(PlayOutcome::play, o -> o, (a, b) -> a));
            List<RecordedPlay> picksOfTheDay = ValuePlayScheduler.selectPicksOfTheDay(
                    yesterdaysPlays.stream().map(PlayOutcome::play).toList());
            if (!picksOfTheDay.isEmpty()) {
                sb.append("🔥 Picks of the Day\n\n");
                for (RecordedPlay pick : picksOfTheDay) {
                    PlayOutcome o = outcomeByPlay.get(pick);
                    sb.append(statusEmoji(o.status())).append(" ").append(formatPlayLine(pick)).append("\n\n");
                }
            }
            Set<RecordedPlay> picksOfTheDaySet = Set.copyOf(picksOfTheDay);
            for (PlayOutcome o : yesterdaysPlays) {
                if (picksOfTheDaySet.contains(o.play())) {
                    continue;
                }
                sb.append(statusEmoji(o.status())).append(" ").append(formatPlayLine(o.play())).append("\n\n");
            }
        }

        if (!newlyResolvedFromEarlierDays.isEmpty()) {
            sb.append("\nPreviously pending, now resolved:\n\n");
            for (PlayOutcome o : newlyResolvedFromEarlierDays) {
                sb.append(statusEmoji(o.status())).append(" (").append(o.datePosted()).append(") ")
                        .append(formatPlayLine(o.play())).append("\n\n");
            }
        }

        return sb.toString().strip();
    }

    /** Straight unit accounting for the day: each GREEN play's confidenceUnits adds, each RED play's
     *  subtracts, PENDING plays don't count yet (their outcome isn't known). Not an actual-payout P&L
     *  calculation (that would need the real American odds per play) — this mirrors the plain
     *  "unit" convention a sizing call like 3u is normally scored against: a win pays back its own
     *  size in units, a loss costs its own size, regardless of the odds. */
    private String formatTotalProfit(List<PlayOutcome> yesterdaysPlays) {
        int profitUnits = yesterdaysPlays.stream()
                .filter(o -> !PlayOutcome.PENDING.equals(o.status()))
                .mapToInt(o -> PlayOutcome.GREEN.equals(o.status())
                        ? o.play().confidenceUnits() : -o.play().confidenceUnits())
                .sum();
        return "Total Profit: " + (profitUnits >= 0 ? "+" + profitUnits : String.valueOf(profitUnits)) + "u";
    }

    private String statusEmoji(String status) {
        return switch (status) {
            case PlayOutcome.GREEN -> "✅";
            case PlayOutcome.RED -> "❌";
            default -> "⏳";
        };
    }

    /** Enough to tell which exact play this was — subject, market type, line, and the units it was
     *  originally sized at — but no odds, implied/estimated probabilities, or reasoning (that's all in
     *  the 7:30am report already; this is a pass/fail scoreboard, not a second copy of the research).
     *  Units stay in since they're what {@link #formatTotalProfit} added/subtracted for this play, so
     *  the per-play lines back up the day's total rather than leaving it unverifiable. Same subject/
     *  market/line prefix {@link RecordedPlay#format()} uses, just without the trailing odds/
     *  probabilities and reasoning line. */
    private String formatPlayLine(RecordedPlay play) {
        return "%s — %s: %s %du".formatted(
                play.displaySubject(), play.marketType(), play.line(), play.confidenceUnits());
    }

    private void notifyUser(JDA jda, String message) {
        jda.retrieveUserById(authorizedUserId).queue(
                user -> user.openPrivateChannel().queue(
                        channel -> DiscordMessages.sendChunked(channel, message),
                        error -> log.error("Failed to open Discord DM channel for play-grading report", error)),
                error -> log.error("Failed to retrieve Discord user for play-grading report", error));
    }
}
