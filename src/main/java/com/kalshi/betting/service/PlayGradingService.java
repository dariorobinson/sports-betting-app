package com.kalshi.betting.service;

import com.kalshi.betting.client.KalshiApiClient;
import com.kalshi.betting.client.dto.Market;
import com.kalshi.betting.orchestrator.RecordedPlay;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Grades one recorded play against Kalshi's real settlement result for its specific market ticker.
 * Fails closed to PENDING on any lookup problem — same precedent as
 * {@code SportsCatalogService#isComboEligible} — so one bad/slow market lookup never breaks a whole
 * grading run or mis-grades a play it couldn't actually verify.
 */
@Service
public class PlayGradingService {

    private static final Logger log = LoggerFactory.getLogger(PlayGradingService.class);

    private final KalshiApiClient kalshiApiClient;

    public PlayGradingService(KalshiApiClient kalshiApiClient) {
        this.kalshiApiClient = kalshiApiClient;
    }

    /** @return {@link PlayOutcome#GREEN}, {@link PlayOutcome#RED}, or {@link PlayOutcome#PENDING}
     *          (not settled yet, or the lookup failed — carry forward and retry on a later run). */
    public String grade(RecordedPlay play) {
        try {
            Market market = kalshiApiClient.getMarket(play.marketTicker()).market();
            if (market == null) {
                return PlayOutcome.PENDING;
            }
            String result = market.result();
            if (result == null || result.isBlank() || "scalar".equalsIgnoreCase(result)) {
                // Blank = not settled yet. "scalar" would be unexpected for these binary sports
                // markets — don't guess at a winner, just carry it forward.
                return PlayOutcome.PENDING;
            }
            return result.equalsIgnoreCase(play.recommendedSide()) ? PlayOutcome.GREEN : PlayOutcome.RED;
        } catch (Exception e) {
            log.warn("Failed to grade play on market {} — leaving PENDING", play.marketTicker(), e);
            return PlayOutcome.PENDING;
        }
    }
}
