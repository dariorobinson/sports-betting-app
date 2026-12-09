package com.kalshi.betting.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.kalshi.betting.orchestrator.RecordedPlay;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * File-backed persistence for every play ever recorded by the 7:30am value-play report, so
 * {@code PlayGradingScheduler} can look them back up at midnight and check whether they hit. No DB —
 * this app has no other persistence need, and a flat JSON file of day-by-day plays is small
 * (tens of entries a day) for as long as this app will realistically run.
 * <p>
 * Uses its own plain (classic Jackson 2.x) {@link ObjectMapper} rather than Boot's auto-configured
 * one, same reasoning {@code ToolServices} already documents: Boot 4's bean is the newer Jackson 3.x
 * flavor and isn't needed for a simple file read/write.
 */
@Service
public class PlayRecordStore {

    private static final Logger log = LoggerFactory.getLogger(PlayRecordStore.class);

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final File storeFile;

    public PlayRecordStore(@Value("${app.data-dir}") String dataDir) {
        File dir = new File(dataDir);
        if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
            log.warn("Could not create data directory {} — play-outcome persistence will fail", dir.getAbsolutePath());
        }
        this.storeFile = new File(dir, "play-outcomes.json");
    }

    /** @throws IllegalStateException if the file exists but can't be parsed — deliberately NOT
     *          treated as "empty" (that was a real production bug: a parse failure silently became an
     *          empty list, which {@link #saveAll} then happily persisted, permanently erasing a full
     *          day's plays). An empty list is only ever "correct" when there's genuinely no file yet. */
    public synchronized List<PlayOutcome> loadAll() {
        if (!storeFile.exists()) {
            return new ArrayList<>();
        }
        try {
            PlayOutcome[] outcomes = MAPPER.readValue(storeFile, PlayOutcome[].class);
            return new ArrayList<>(List.of(outcomes));
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read play-outcome store at "
                    + storeFile.getAbsolutePath() + " — refusing to treat this as empty, since that would "
                    + "let a subsequent save silently erase whatever is actually in the file", e);
        }
    }

    public synchronized void saveAll(List<PlayOutcome> outcomes) {
        try {
            MAPPER.writeValue(storeFile, outcomes);
        } catch (IOException e) {
            log.error("Failed to write play-outcome store at {}", storeFile.getAbsolutePath(), e);
        }
    }

    /** Appends one new PENDING entry per play for {@code date} — called once per day, right after
     *  the 7:30am report's final deduped/filtered play list is built. */
    public synchronized void append(LocalDate date, List<RecordedPlay> plays) {
        List<PlayOutcome> all = loadAll();
        for (RecordedPlay play : plays) {
            all.add(new PlayOutcome(date, play, PlayOutcome.PENDING));
        }
        saveAll(all);
    }
}
