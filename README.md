# Kalshi Sports Value-Play Research Assistant

A Spring Boot app that researches sports betting value on Kalshi and reports it — it does **not**
place, cancel, or modify any bet. It compares real statistics (ESPN + web search) against Kalshi's
live market prices to find plays where the data suggests a meaningfully better true probability than
Kalshi's price implies, across College Football, Soccer, NFL, NBA, NCAA Men's Basketball, and NHL —
Moneyline, Spread, Point Total, Team Total, player props, and game props, not just moneyline —
factoring in live weather conditions for outdoor sports (NFL, NCAAF, soccer) where rain/snow/extreme
conditions can suppress scoring beyond what season stats alone would suggest. Built
against Kalshi's Trade API v2 (`openapi.yaml` in this repo) for **market data only** — browsing
series, events, markets, and order books, all public/read-only endpoints.

Deploying to a server? See [DEPLOY.md](DEPLOY.md) (jar + systemd on EC2).

## How it works

- Every morning (7:30am America/Chicago by default), [`ValuePlayScheduler`](src/main/java/com/kalshi/betting/scheduler/ValuePlayScheduler.java)
  runs one independent research task per (sport, individual market/stat type) — 30 tasks on a normal
  day: game lines researched separately from each individual prop type for CFB/Soccer/NFL/NBA/NHL
  (e.g. NBA alone splits into Points/Rebounds/Assists/Steals/Blocks/Threes Made as 6 separate tasks,
  not one bundled "player props" task), plus one for NCAA Men's Basketball (game lines only — no
  player props exist for that sport on Kalshi). Splitting this granularly — not just lines from props,
  but each individual stat type from every other one — is what actually gets full coverage in one
  autonomous run instead of requiring manual follow-up chat questions: confirmed in production twice,
  first that one call per sport reliably researched only ONE category (lines OR props, not both), then
  that even a single "player props" task bundling 5-6 stat types reliably wrote up plays for only ONE
  of them (e.g. NBA Points) and silently never got to the rest.

  Each sport's full market board is fetched directly in Java — AT MOST ONCE per sport per run
  ([`ValuePlayScheduler.buildTasksForToday`](src/main/java/com/kalshi/betting/scheduler/ValuePlayScheduler.java),
  calling [`SportsCatalogService.getSportBoard`](src/main/java/com/kalshi/betting/service/SportsCatalogService.java)
  the same way [`GetSportBoardTool`](src/main/java/com/kalshi/betting/orchestrator/tool/GetSportBoardTool.java)
  does) — sliced down to just the one market-type group a task cares about, and embedded directly as
  JSON in that task's prompt. The model never calls GetSportBoardTool for these tasks at all; it isn't
  even offered the tool. This matters for cost specifically: before this, every one of a sport's several
  sibling tasks (e.g. NBA's 7) independently called GetSportBoardTool and each paid full Anthropic
  input-token price for the SAME entire board — confirmed as the dominant driver of this app's API
  cost once task count grew to one-per-market-type. One real fetch per sport per run, reused and sliced
  for every sibling task, instead of N redundant ones. Game count for today (used to decide whether a
  category needs splitting into sub-tasks — see below) is derived from that same already-fetched board
  slice too, no separate lookup needed. The board also bulk-carries every playing team's current
  injury report (`injuryReports`) and full recent game-by-game log (`teamRecentForm`, not just a
  scoring average — confirmed live that an average alone wasn't enough, since the required play format
  demands citing specific recent results like "beat Kentucky 28-14") the same way — `GetInjuryReportTool`
  was "mandatory for both teams before finalizing any play," and `GetTeamRecentFormTool` was confirmed
  via production logs to get called 8-10 times in single tasks that only recorded 2 plays each; neither
  is offered to these tasks anymore, for the same reason GetSportBoardTool isn't.

  These three bulk fields are then PRUNED down to just the teams/players actually appearing in each
  task's own slice before being embedded — not the whole sport's roster. This turned out to matter a
  lot: without it, a narrowly-scoped task like "NHL — First Goalscorer" (2 games) was still burning
  ~105,000 input tokens reading data for every team and player in the *entire* NHL slate, including
  sports/categories it had nothing to do with, and a single busy task ("NBA — Threes Made") ran up
  3.3 million cache_read tokens by itself — confirmed directly from production logs, not guessed.
  Pruning to each task's own relevant teams/players (verified live: a 97% JSON size reduction for a
  typical narrow slice) is what actually brings a task's embedded payload down to what it needs,
  rather than the whole sport's worth of data every single sibling task was otherwise carrying.

  On a quiet day, each task just gets its one full slice; any category having an unusually busy day
  (more games than one task can realistically go deep on) automatically splits into up to a few
  sub-tasks, each embedding ONLY its own chunk of games — so a split task's prompt shrinks along with
  its scope rather than staying sport-sized. This applies uniformly to every sport, including soccer —
  no special-cased clustering for any one sport (confirmed in production: a single combined soccer
  task, spanning all 14 competitions, missed a real play that a follow-up chat question then found —
  this dynamic splitting is the general-purpose fix for that, not a soccer-only one). Each task pulls
  real stats from ESPN ([`sportsdata/`](src/main/java/com/kalshi/betting/sportsdata/)) and the web for
  TODAY's games only (never a future day — this is a same-day research tool, not a swing-trade one),
  and reports every value play it finds by calling
  [`RecordPlayTool`](src/main/java/com/kalshi/betting/orchestrator/tool/RecordPlayTool.java) once per
  play — structured data (league, subject, market, odds, both probabilities, reasoning), not free-text
  prose. That's what lets the final assembly step be plain, free, deterministic Java instead of one or
  two more paid Anthropic calls just to clean up what the model wrote: once every task's plays are
  collected, [`ValuePlayScheduler`](src/main/java/com/kalshi/betting/scheduler/ValuePlayScheduler.java)
  itself drops anything where the model's own estimated probability is below 75%, or where that
  estimate beats Kalshi's implied probability by less than 10 percentage points (Kalshi's implied
  price itself is never used as a filter — only the model's confidence and its edge over the market
  are), drops anything whose American odds on the recommended side are steeper than -200 (a real-money
  risk cap: risk at most 200 to win 100, so a single wrong play never costs several times what a typical
  win pays back — positive odds always pass this trivially, it only rules out heavy favorites; fewer
  plays clearing the bar because of this is intentional, favoring quality/risk control over volume),
  drops anything whose event isn't currently combo-eligible on Kalshi — checked live per event via
  [`SportsCatalogService.isComboEligible`](src/main/java/com/kalshi/betting/service/SportsCatalogService.java),
  since that's a real per-event fact (whether the event appears in any currently-open multivariate
  collection), not something inferable from market type or asserted by the model — collapses the same
  player showing up more than once across different prop types down to their single most valuable
  play, and formats the final report — no model call involved in any of that. Each play also carries a
  1-5 unit sizing call (`confidenceUnits` on `RecordPlayTool`), but since real money is sized off this
  number, **1u is the default**, and anything over 2u should be rare — a play only sizes above 1u if
  the model also names a specific `confidenceFactor`: `INJURY_OR_ROLE_CHANGE` and
  `PROVEN_MATCHUP_HISTORY` are ordinary single structural reasons and are capped at 2u regardless of
  the gap; `HOT_STREAK` (a player's last 2-4 games with no structural explanation) is likewise
  hard-capped at 2u, since a short hot streak is exactly the kind of signal that regresses and
  previously caused real-money losses at higher unit sizes; only `EXCEPTIONAL_MISMATCH` — a SEVERE,
  clearly verifiable advantage, e.g. a star defender out and replaced by a clearly overmatched backup
  guarding this exact star attacker, or the league's best team facing a significantly worse opponent —
  can reach the gap-based ceiling above 2u; `NONE` (the default) or a missing/unrecognized factor fails
  closed to 1u regardless of the model's requested value or the measured gap. Java enforces all of this
  (`RecordedPlay.unitsCeilingForFactor` / `unitsCeilingForGap`) — the model can still size DOWN for a
  matchup it has real reservations about, same prompt-plus-Java-backstop pattern already used for the
  gap/estimate floor itself. The report
  also leads with a "🔥 Picks of the Day" section — up to 5 of the day's highest-conviction plays
  (`ValuePlayScheduler.selectPicksOfTheDay`, ranked by `confidenceUnits` then probability gap, floored
  at 3u so a quiet day surfaces fewer picks rather than padding to 5 regardless of quality) — purely so
  it's easy to tell which handful to actually put in a parlay out of a report that can otherwise run to
  dozens of plays; no extra Anthropic call, it just re-ranks data already captured on each play. It also
  closes with a "🎲 Suggested Parlays (random)" section — up to 3 random 3-4 leg parlays
  (`ValuePlayScheduler.buildRandomParlays`), deliberately NOT ranked or curated by conviction, since this
  exists purely to take the decision-paralysis out of picking which plays to combine; two legs from the
  same event never land in the same parlay (too correlated to be a meaningful parlay), and no leg is
  reused across the different suggested parlays, so the count quietly drops below 3 on a day without
  enough distinct-event legs rather than padding with a thin or duplicate parlay — this is a suggestion
  of which plays to combine, not a guarantee Kalshi's own combo order flow will accept that exact
  cross-event leg set as a single order. The combined report is DMed to one pre-authorized
  Discord user. Nothing is ever placed — see [`docs/instructions.md`](src/main/resources/docs/instructions.md)
  for the exact methodology the model follows.
- Every night at midnight (America/Chicago),
  [`PlayGradingScheduler`](src/main/java/com/kalshi/betting/scheduler/PlayGradingScheduler.java) grades
  the plays the 7:30am report recommended that day and DMs a green/red record of how they actually
  did — e.g. "Yesterday's Plays: 6-2 (75%)" plus a straight unit-accounting "Total Profit: +6u" line
  (each GREEN play's `confidenceUnits` adds, each RED play's subtracts, PENDING doesn't count yet),
  then its own "🔥 Picks of the Day" section (reapplying `ValuePlayScheduler.selectPicksOfTheDay` to
  that day's persisted plays, so it's always consistent with whatever the 7:30am report highlighted)
  with each pick's own ✅/❌/⏳ outcome, followed by the rest of the day's plays each marked the same
  way — a pick is never shown twice. Each 7:30am run persists
  its final play list via [`PlayRecordStore`](src/main/java/com/kalshi/betting/service/PlayRecordStore.java)
  (a flat JSON file under `./data/` by default — no database), and the grading job checks each
  recommended market's real settlement result straight from Kalshi
  (`Market.status`/`Market.result` via [`PlayGradingService`](src/main/java/com/kalshi/betting/service/PlayGradingService.java)
  — `"yes"`/`"no"` compared against the play's own `recommendedSide`) — zero Anthropic API calls
  involved, this whole job is plain Java. A play whose market hasn't settled yet (postponed/delayed
  game) stays pending and is automatically re-checked on the next run rather than being dropped.
- You can also just DM the bot directly any time, with three tiers of scope: a request narrower than a
  whole sport ("what's Kalshi pricing the Chiefs game at", "Luka's scoring prop tonight") is researched
  inline in that one chat turn; a request scoped to one WHOLE sport ("give me NBA plays", "NFL player
  props") triggers the same per-market-type research cycle as the scheduled report, scoped to just that
  sport (`RunSportResearchTool`) — confirmed in production that one turn asked for a whole sport's
  plays reliably covers only one prop type (e.g. NBA Points) and silently skips the rest, the exact
  problem this cycle exists to prevent; a genuinely unscoped "give me every possible play today"
  triggers the same cycle across every sport (`RunFullSlateResearchTool`) — see
  `docs/instructions.md` for the exact routing rule.
- **Auth**: Kalshi requires every private-endpoint request (order books, settlement history) to
  carry three headers — `KALSHI-ACCESS-KEY`, `KALSHI-ACCESS-TIMESTAMP`, `KALSHI-ACCESS-SIGNATURE` —
  where the signature is an RSA-PSS (SHA-256) signature over `timestamp + HTTP_METHOD + request_path`,
  signed with your API key's private key. That's implemented in
  [`KalshiRequestSigner`](src/main/java/com/kalshi/betting/auth/KalshiRequestSigner.java). Market
  browsing itself (series/events/markets) is public and needs no credentials at all.

## 1. Get Kalshi API credentials (optional, but needed for order books and P&L tracking)

1. Create a Kalshi account (production: https://kalshi.com, demo: https://demo.kalshi.co).
2. In account settings, generate an API key. Kalshi will show you an **API Key ID** and have you
   generate an RSA key pair — save the **private key PEM**, Kalshi only shows it once.
3. If your private key is in PKCS#1 format (`-----BEGIN RSA PRIVATE KEY-----`), convert it to
   PKCS#8 (what this app expects):
   ```bash
   openssl pkcs8 -topk8 -nocrypt -in rsa_key.pem -out pkcs8_key.pem
   ```

## 2. Configure the app

Set these environment variables before starting the app:

```bash
export KALSHI_API_KEY_ID="your-api-key-id"
export KALSHI_PRIVATE_KEY_PATH="/path/to/pkcs8_key.pem"   # or KALSHI_PRIVATE_KEY_PEM="$(cat pkcs8_key.pem)"

# Demo environment (paper trading) — recommended for first runs:
export KALSHI_BASE_URL="https://demo-api.kalshi.co/trade-api/v2"

# Production:
# export KALSHI_BASE_URL="https://api.elections.kalshi.com/trade-api/v2"
```

Browsing markets (series/events/games) works even without credentials configured — those endpoints
are public. Order books and settlement/P&L history require them.

### Other environment variables

| Variable | Default | Purpose |
|---|---|---|
| `PORT` | `8080` | HTTP port |
| `SERVER_ADDRESS` | `127.0.0.1` | Bind address. **Leave this on loopback for any deployed environment** — this app's own API has no auth by default, so only a co-located process (e.g. a Discord bot on the same box) should be able to reach it. Only widen this behind your own reverse proxy / security-group rules. |
| `APP_API_KEY` | unset | If set, requires a matching `X-App-Api-Key` header on all `/api/**` calls except `/api/status`. Defense-in-depth on top of the loopback binding, not a replacement for it. |
| `APP_DATA_DIR` | `./data` | Where `PlayRecordStore` persists each day's recommended plays for the midnight grading job (`play-outcomes.json`). |
| `KALSHI_CONNECT_TIMEOUT` / `KALSHI_READ_TIMEOUT` | `10s` / `30s` | Timeouts for calls to Kalshi. Steady-state calls finish in well under a second; these are generous enough to survive a cold JVM's first HTTPS call without tripping. |

Hit `GET /api/status` any time (no key needed) to confirm what a running instance is actually
configured with — useful right after a deploy.

## 3. Run it

```bash
./mvnw spring-boot:run
```

Then open http://localhost:8080 for a minimal browser UI to browse sports and games. Or use the
REST API directly:

```bash
# Browse
curl localhost:8080/api/sports
curl localhost:8080/api/sports/KXNFLGAME/games
curl localhost:8080/api/sports/games/KXNFLGAME-25JAN01DALPHI
curl "localhost:8080/api/sports/markets/KXNFLGAME-25JAN01DALPHI-DAL/orderbook"

# Realized P&L from Kalshi's own settlement history (today/week/month)
curl localhost:8080/api/pnl

# Manually trigger the daily value-play research + Discord report on demand
curl -X POST localhost:8080/api/scheduler/value-plays/run

# Manually trigger the green/red grading report on demand (instead of waiting for midnight)
curl -X POST localhost:8080/api/scheduler/value-plays/grade
```

## Discord bot

This app runs its own Discord bot in-process — no external CLI/agent session required. It uses
**JDA** to connect to Discord's gateway directly and the **Anthropic Java SDK** to run an agentic
tool-calling loop over the `sportsdata`/`SportsCatalogService` layer, plus Anthropic's server-side
web search tool for anything ESPN's structured data doesn't cover.

- **Access control**: only DMs from one pre-authorized Discord user ID are acted on — everyone
  else, and all server/channel messages, are silently ignored. See
  [`DiscordListener`](src/main/java/com/kalshi/betting/discord/DiscordListener.java).
- **Read-only, advisory only**: there is no tool anywhere in this app that places, cancels, or
  modifies a Kalshi order. The model can only browse markets, pull ESPN stats, and search the web.
- **Per-user conversation history** is kept in memory only (`OrchestratorService`) — it resets on
  restart. The scheduled daily report runs stateless (no memory of past reports), by design — see
  the javadoc on `OrchestratorService.chatOnce`.

### Setup

```bash
export DISCORD_BOT_TOKEN="your-bot-token"                # Discord Developer Portal -> your app -> Bot
export DISCORD_AUTHORIZED_USER_ID="your-discord-user-id"  # enable Developer Mode -> right-click yourself -> Copy User ID
export ANTHROPIC_API_KEY="your-anthropic-api-key"         # console.anthropic.com
```

Without `DISCORD_BOT_TOKEN` set, the bot simply doesn't start — the REST API and web UI work
exactly as before with no Discord dependency at all (check the startup log for a clear message
either way, no silent failure).

Tool classes live in `orchestrator/tool/` — each is a thin adapter (`Supplier<String>` + Jackson
annotations for the model-facing schema) over one service method: `GetSportBoardTool` (every game
line/player prop/game prop for a sport, today only, in one call), `ListSportsTool`, `ListGamesTool`,
`GetGameTool`, `GetMarketOrderbookTool` (Kalshi market data), `GetTeamAnalyticsTool`,
`GetIndividualAnalyticsTool`, `GetTeamRecentFormTool`, `GetPlayerRecentStatsTool`, `GetInjuryReportTool`
(ESPN stats).

Dependency versions (`com.anthropic:anthropic-java:2.17.0`, `net.dv8tion:JDA:5.3.0`) are matched
to a proven-working combination rather than latest — JDA in particular has a major version line
(6.x) with unverified compatibility here.

## Project layout

```
config/        Kalshi connection properties, RestClient bean, API key filter, Anthropic client bean
auth/          RSA-PSS request signing
client/        Low-level typed Kalshi API client (read-only market data + settlements) + DTOs
service/       Sports catalog browsing (series -> events -> markets), P&L tracking
sportsdata/    ESPN-backed team/player analytics (standings, head-to-head, recent form, box scores)
web/           This app's own REST API + DTOs
discord/       JDA-based Discord bot (gateway connection, DM/allowlist gate)
scheduler/     Daily value-play report (research + Discord DM) + midnight green/red grading job
orchestrator/  Anthropic tool-calling loop + tool classes wrapping the sportsdata/service layers
```

Note on Spring Boot 4.1.0: it split `RestClient`/`RestClientAutoConfiguration` out of
`spring-boot-starter-web` into its own module — `spring-boot-starter-restclient` is required
explicitly, or the `RestClient.Builder` bean (and with it, correct snake_case JSON parsing from
Kalshi) won't exist. Also, its auto-configured `ObjectMapper` is the newer Jackson 3.x
(`tools.jackson`) flavor, a different class than the classic `com.fasterxml.jackson.databind.ObjectMapper`
— that's why `ToolServices` constructs its own plain instance rather than injecting Spring's.

## Notes / limitations

- Covers sports market discovery (series → events/games → markets) and order books, plus realized
  P&L from settlement history — exposed both as a REST API and via the Discord bot's tool set — not
  the full Kalshi API surface. There is deliberately no order-placement, combo/RFQ, or
  portfolio-balance capability anywhere in this app anymore.
- `tools/mispricing_pipeline.py` is a separate, standalone local script (Python stdlib only) that
  compares `sports-stats-analyst` subagent estimates against live Kalshi prices — unrelated to the
  Discord bot's own research flow, see [`tools/README.md`](tools/README.md).
- No database — the only persistence is a flat JSON file (`./data/play-outcomes.json` by default,
  `APP_DATA_DIR` to override) recording each day's plays for the midnight grading job; everything
  else is a thin, stateless pass-through to Kalshi and ESPN.
