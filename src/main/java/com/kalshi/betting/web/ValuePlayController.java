package com.kalshi.betting.web;

import com.kalshi.betting.scheduler.PlayGradingScheduler;
import com.kalshi.betting.scheduler.ValuePlayScheduler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Manual triggers for the daily value-play report and its midnight grading follow-up — protected
 * the same as every other {@code /api/**} endpoint by {@link com.kalshi.betting.config.ApiKeyFilter}
 * and by the app's default loopback-only network binding.
 * <p>
 * {@code POST /api/scheduler/value-plays/run} runs the exact same research-and-DM cycle as the
 * {@code @Scheduled} 7:30am job — never places a bet, just on demand instead of waiting for 7:30am.
 * {@code POST /api/scheduler/value-plays/grade} runs the exact same grading-and-DM cycle as the
 * {@code @Scheduled} midnight job, on demand instead of waiting for midnight.
 */
@RestController
@RequestMapping("/api/scheduler")
public class ValuePlayController {

    private final ValuePlayScheduler valuePlayScheduler;
    private final PlayGradingScheduler playGradingScheduler;

    public ValuePlayController(ValuePlayScheduler valuePlayScheduler, PlayGradingScheduler playGradingScheduler) {
        this.valuePlayScheduler = valuePlayScheduler;
        this.playGradingScheduler = playGradingScheduler;
    }

    @PostMapping("/value-plays/run")
    public String runValuePlays() {
        return valuePlayScheduler.execute();
    }

    @PostMapping("/value-plays/grade")
    public String gradeValuePlays() {
        return playGradingScheduler.execute();
    }
}
