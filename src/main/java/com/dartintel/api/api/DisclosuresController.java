package com.dartintel.api.api;

import com.dartintel.api.api.dto.ByTickerResponse;
import com.dartintel.api.api.dto.DisclosureSummaryDto;
import com.dartintel.api.api.dto.RecentFilingDto;
import com.dartintel.api.api.dto.RecentFilingsResponse;
import com.dartintel.api.api.dto.SampleResponses;
import com.dartintel.api.ingestion.Disclosure;
import com.dartintel.api.ingestion.DisclosureRepository;
import com.dartintel.api.payment.X402Paywall;
import com.dartintel.api.summarization.DisclosureSummary;
import com.dartintel.api.summarization.DisclosureSummaryRepository;
import com.dartintel.api.summarization.SummaryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/v1/disclosures")
@RequiredArgsConstructor
@Validated
@Tag(name = "Disclosures", description = "DART disclosure intelligence — free metadata browsing and paid AI summaries.")
public class DisclosuresController {

    /** Free feed page bounds — out-of-range {@code limit} is clamped, not rejected (round-21). */
    static final int RECENT_LIMIT_MIN = 1;
    static final int RECENT_LIMIT_MAX = 100;

    private final DisclosureSummaryRepository summaryRepository;
    private final DisclosureRepository disclosureRepository;
    private final SummaryService summaryService;
    private final com.dartintel.api.summarization.PaidSummaryQualityMonitor paidSummaryQualityMonitor;

    /**
     * Free metadata feed of recent filings across every listed company.
     * The intended agent flow is: hit this to discover what just
     * happened, then either pay for a single summary via
     * {@code /{rcptNo}/summary} or for a company-scoped batch via
     * {@code /by-ticker/{ticker}}.
     *
     * <p>Round-15b enriched the per-row shape: when a filing's summary
     * is already in the cache, the row carries the AI-derived
     * classification fields ({@code importanceScore}, {@code eventType},
     * {@code sectorTags}, {@code tickerTags}, {@code actionableFor})
     * alongside the raw DART metadata. The cached fields cost the
     * operator nothing (no extra LLM call, no extra DB write — the
     * data is already in {@code disclosure_summary}) and let agents
     * rank-order which filings are worth paying 0.005 USDC for. The
     * actual English summary text stays paid.
     */
    @GetMapping("/recent")
    @SecurityRequirements // unauthenticated, no payment required
    @Operation(
            summary = "Free English feed of recent DART filings (optionally one ticker)",
            description = """
                    A free, wallet-free English view of what Korean listed
                    companies just filed. Every row carries the English
                    company name (`corpNameEn`), an English filing-type label
                    (`reportNmEn`), the canonical event type, an importance
                    score (1–10), a `numericExpectation` flag for whether the
                    filing class normally contains hard numbers, and
                    `sourceUrl` — the link to the original DART document.

                    Pass `ticker` to watch a single company; omit it for the
                    market-wide feed. Either way this endpoint never charges
                    and never requires a wallet.

                    What stays paid is the *explanation*: the paraphrased
                    English summary of what a filing actually says lives
                    behind `/v1/disclosures/summary` (0.005 USDC) and
                    `/v1/disclosures/by-ticker` (0.005 × limit). Use this feed
                    to decide which filings are worth that.

                    Polling-friendly: every 200 carries an `ETag`. Send it
                    back as `If-None-Match` and an unchanged feed answers
                    `304 Not Modified` with an empty body, so a 30-second
                    poll loop costs nothing between filings.
                    """
    )
    public ResponseEntity<RecentFilingsResponse> getRecent(
            @Parameter(description = "Max filings to return (1-100, default 20). Values outside "
                    + "the range are clamped, never rejected.")
            @RequestParam(value = "limit", defaultValue = "20") int limit,
            @Parameter(description = "Look back this many hours (1-168, default 24).")
            @RequestParam(value = "since_hours", defaultValue = "24") @Min(1) @Max(168) int sinceHours,
            @Parameter(description = "Optional six-digit KRX ticker to watch a single company, "
                    + "e.g. `005930`. Omit for the market-wide feed. Resolve a name to a ticker "
                    + "with the free `/v1/companies?q=<name>`.", example = "005930")
            @RequestParam(value = "ticker", required = false)
            @Pattern(regexp = "^[0-9A-Z]{6,7}$",
                    message = "ticker must be 6–7 alphanumeric characters (KRX SPAC tickers can include letters)")
            String ticker
    ) {
        // Round-21: clamp rather than reject. The free feed is polled by
        // unattended scripts; one spent a full day retrying limit>100
        // against a 400. llms.txt has always documented clamping here,
        // and a clamped page costs nothing extra (metadata only, cache
        // read-only). Paid endpoints keep their 400 because a clamped
        // count would silently change the price an agent signs for.
        limit = Math.max(RECENT_LIMIT_MIN, Math.min(RECENT_LIMIT_MAX, limit));
        Instant threshold = Instant.now().minus(sinceHours, ChronoUnit.HOURS);
        // Round-19: the ticker filter is free on purpose. The paid
        // product is the summary text, not the fact that a filing
        // exists — see DisclosureRepository.findRecentSinceForTicker.
        List<Disclosure> recent = (ticker == null || ticker.isBlank())
                ? disclosureRepository.findRecentSince(threshold, PageRequest.of(0, limit))
                : disclosureRepository.findRecentSinceForTicker(ticker, threshold, PageRequest.of(0, limit));
        // Single bulk lookup against the summary cache, same pattern as
        // /by-ticker. Read-only — never triggers an LLM call. Filings
        // without a cached summary just stay un-enriched; the response
        // still carries the bare DART metadata as before.
        Map<String, DisclosureSummary> cached = summaryRepository
                .findAllById(recent.stream().map(Disclosure::getRcptNo).toList())
                .stream()
                .collect(java.util.stream.Collectors.toMap(
                        DisclosureSummary::getRcptNo,
                        s -> s,
                        (a, b) -> a));
        List<RecentFilingDto> filings = recent.stream()
                .map(d -> {
                    DisclosureSummary s = cached.get(d.getRcptNo());
                    return s == null ? RecentFilingDto.from(d) : RecentFilingDto.from(d, s);
                })
                .toList();
        // Public market-wide feed — same shape per `(limit, sinceHours)`
        // tuple for any caller. A 30-second TTL matches the DART poll
        // interval, so a Cloudflare cache rule on this path absorbs
        // repeat polling at the edge instead of waking up Tomcat.
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(java.time.Duration.ofSeconds(30)).cachePublic())
                .body(new RecentFilingsResponse(filings));
    }

    /**
     * Free hardcoded sample of the paid response shape, for agent /
     * SDK developers who want to verify schema, summary length, and
     * field semantics without funding a wallet first. Pulled from
     * {@link SampleResponses}, which is sourced from a real Base
     * mainnet paid call ({@code rcpt_no=20260430800106}, Samsung
     * Electronics 2026-Q1 dividend, settled at the BaseScan tx in
     * the {@code sampleSettlementTxUrl} field of {@code /v1/pricing}).
     *
     * <p>This endpoint is safe to call as often as desired — it
     * returns a constant, never touches DART, never calls Gemini,
     * never charges. Ship-day intent: collapse the gap that 24h of
     * round-11 traffic logs revealed (140 OpenAPI scrapes + 22
     * x402-discovery hits → 0 external paid calls). Agents can now
     * see exactly what 0.005 USDC buys before signing anything.
     */
    @GetMapping("/sample")
    @SecurityRequirements // free, unauthenticated — explicit sample endpoint
    @Operation(
            summary = "Free sample of the paid /summary response shape",
            description = """
                    Returns a constant body-aware example summary, sourced
                    from a real Base mainnet paid call against Samsung
                    Electronics' 2026-Q1 quarterly dividend filing
                    (`rcpt_no=20260430800106`). Use this to inspect the
                    response schema, summary length, importance/event
                    taxonomy, and field semantics without funding a wallet
                    or making a paid call.

                    The shape is identical to what `GET /v1/disclosures/summary?rcptNo=...`
                    returns for any real receipt number. The byTicker
                    endpoint returns an array of objects with the same
                    per-row shape.
                    """,
            responses = @ApiResponse(
                    responseCode = "200",
                    description = "Constant sample response — never paid, never charged.",
                    content = @Content(schema = @Schema(implementation = DisclosureSummaryDto.class)))
    )
    public ResponseEntity<DisclosureSummaryDto> getSample() {
        // Long Cache-Control because the value is immutable —
        // changing the sample requires a code deploy. Letting
        // Cloudflare cache this at the edge keeps the lookup off
        // Tomcat for the typical agent crawler traffic shape we
        // saw in the round-11 logs.
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(java.time.Duration.ofHours(24)).cachePublic())
                .body(SampleResponses.sampleSummary());
    }

    /**
     * Paid batch of AI summaries for one Korean company. Pricing scales
     * linearly with {@code limit} via the {@link X402Paywall} per-result
     * mode — agents declare their batch size up front and the 402
     * response advertises {@code limit × 0.005 USDC}.
     *
     * <p>Inputs use query parameters (not path parameters) so the bazaar
     * v1 input schema, which only has buckets for {@code queryParams},
     * {@code bodyFields}, and {@code headerFields}, can faithfully
     * declare the {@code ticker} requirement to autonomous x402 agents.
     * Path parameters silently dropped through the OpenAPI → bazaar
     * translation in earlier versions, leaving the endpoint discoverable
     * but un-callable from raw discovery.
     */
    @GetMapping("/by-ticker")
    @X402Paywall(
            priceUsdc = "0.005",
            pricingMode = X402Paywall.Mode.PER_RESULT,
            countQueryParam = "limit",
            defaultCount = 5,
            maxCount = 50,
            requiredQueryParams = {"ticker"},
            description = "AI summaries for the most recent DART filings of a Korean ticker"
    )
    @Operation(
            summary = "Get AI summaries for the most recent filings of a Korean ticker",
            description = """
                    Costs **0.005 USDC × limit** on Base, settled via x402.
                    Default limit is 5 → 0.025 USDC. Limit is capped at 50.
                    Returns up to {@code limit} summaries, newest first; if
                    the company has fewer recent filings than requested the
                    response is shorter and the agent has overpaid for the
                    missing slots — pre-filter with {@code /v1/disclosures/recent}
                    if budget is tight. If any of those filings cannot be
                    summarised right now the call returns 503 and is not
                    charged; retry later.

                    Workflow: call free `/v1/companies?q=<name>` to resolve a
                    Korean company name to its six-digit KRX ticker, then pass
                    that ticker here.
                    """
            // x-payment-info extension is injected at runtime by
            // X402OpenApiCustomizer so the wallet, network, asset
            // address, and EIP-712 token name/version match the
            // currently-running x402 config rather than a hardcoded
            // mainnet snapshot.
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "Payment accepted; up to `limit` summaries returned, newest first.",
                    content = @Content(schema = @Schema(implementation = ByTickerResponse.class))),
            @ApiResponse(
                    responseCode = "402",
                    description = "Payment required — body carries the x402 `accepts` block with the limit-scaled amount.",
                    content = @Content(mediaType = "application/json")),
            @ApiResponse(
                    responseCode = "404",
                    description = "No filings on record for this ticker — not charged.",
                    content = @Content(mediaType = "application/json")),
            @ApiResponse(
                    responseCode = "503",
                    description = "A filing could not be summarised right now — not charged; retry later.",
                    content = @Content)
    })
    public ResponseEntity<ByTickerResponse> getByTicker(
            @Parameter(description = "Six-digit KRX ticker, e.g. `005930` for Samsung Electronics. " +
                    "Use the free `/v1/companies?q=<name>` endpoint first to resolve a company name.",
                    example = "005930", required = true)
            @RequestParam("ticker")
            @NotBlank
            @Pattern(regexp = "^[0-9A-Z]{6,7}$",
                    message = "ticker must be 6–7 alphanumeric characters (KRX SPAC tickers can include letters)")
            String ticker,
            @Parameter(description = "Max filings to return (1-50, default 5). Each costs 0.005 USDC.")
            @RequestParam(value = "limit", defaultValue = "5") @Min(1) @Max(50) int limit
    ) {
        List<Disclosure> recent = disclosureRepository
                .findByTickerRecent(ticker, PageRequest.of(0, limit));
        if (recent.isEmpty()) {
            throw new NoFilingsException(ticker);
        }
        // Single bulk lookup for the warm-cache path — keeps latency
        // O(1) DB round-trips when every summary is already cached.
        List<String> rcptNos = recent.stream().map(Disclosure::getRcptNo).toList();
        Map<String, DisclosureSummary> byRcptNo = new java.util.HashMap<>(
                summaryRepository.findAllById(rcptNos)
                        .stream()
                        .collect(java.util.stream.Collectors.toMap(
                                DisclosureSummary::getRcptNo,
                                s -> s,
                                (a, b) -> a)));
        // Lazy-fill missing summaries. Each cache miss triggers a
        // single LLM call inside SummaryService (single-flight Redis
        // lock prevents duplicate spend across concurrent callers).
        // Cold-cache by-ticker is therefore p99 = limit × LLM-latency
        // (~8 s per row); warm-cache by-ticker is unchanged. The
        // settlement-on-2xx invariant means a generation failure
        // surfaces as a 5xx and the caller is not charged.
        for (Disclosure d : recent) {
            DisclosureSummary existing = byRcptNo.get(d.getRcptNo());
            // Round-16 fix: round-15c writes a rule-based classifier
            // stub (summary_en = NULL) for every ingested filing, so a
            // bare `containsKey` is now always true and used to skip
            // LLM generation — shipping a null summaryEn on a paid call.
            // Generate when the row is absent OR is a stub without the
            // LLM-produced English text.
            if (existing == null || !existing.hasLlmSummary()) {
                summaryService.summarize(d.getRcptNo());
                summaryRepository.findById(d.getRcptNo())
                        .ifPresent(s -> byRcptNo.put(d.getRcptNo(), s));
            }
        }
        // Round-18: iterate the Disclosure (not the summary) so each paid
        // row can carry the company identity — Korean + English name and
        // the English filing-type label — instead of shipping a bare
        // six-digit ticker the buyer has to resolve in a second call.
        List<DisclosureSummaryDto> summaries = recent.stream()
                // Never deliver a classifier stub on a paid call — only
                // rows that actually carry the LLM English summary.
                .filter(d -> {
                    DisclosureSummary s = byRcptNo.get(d.getRcptNo());
                    return s != null && s.hasLlmSummary();
                })
                .map(d -> DisclosureSummaryDto.from(byRcptNo.get(d.getRcptNo()), d))
                .toList();
        // Guardrail: filings we had on file but could not serve a real
        // LLM summary for (generation failure, or — pre-round-16 — a
        // stub that slipped through). `recent.size()` is the number of
        // filings that exist for the ticker (≤ limit); the shortfall
        // below the delivered count is a quality regression signal,
        // distinct from "the ticker simply has fewer than `limit`
        // filings" (which is limit − recent.size(), expected and fine).
        int degraded = recent.size() - summaries.size();
        if (degraded > 0) {
            paidSummaryQualityMonitor.recordDegraded("by-ticker", degraded);
            // Round-25: the signed EIP-3009 amount covers every slot and
            // cannot be settled partially, so a filing we failed to
            // summarise makes the whole call uncharged — 503 keeps
            // settlement off, same contract as /summary. Summaries that
            // did generate are cached, so the retry is fast and complete.
            return ResponseEntity
                    .status(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE)
                    .build();
        }
        // chargedFor / delivered diverge when a ticker has fewer recent
        // filings than `limit`. `count` is the legacy alias
        // of `delivered` retained for v0.2.x SDK shape compatibility.
        return ResponseEntity.ok(new ByTickerResponse(
                ticker,
                summaries.size(),
                limit,
                summaries.size(),
                summaries
        ));
    }

    @GetMapping("/summary")
    @X402Paywall(
            priceUsdc = "0.005",
            requiredQueryParams = {"rcptNo"},
            description = "AI-generated English summary of a Korean DART disclosure"
    )
    @Operation(
            summary = "Get an AI-generated English summary of a DART disclosure",
            description = """
                    Costs **0.005 USDC** on Base, settled via x402. Returns a
                    paraphrased English summary, a 1–10 importance score,
                    the canonical event type, and ticker / sector / audience
                    tags. The summary is generated once per receipt number
                    and served from cache thereafter — the price does not
                    change between cold and warm calls, but the LLM cost is
                    only paid by the first caller globally.

                    Receipt numbers (`rcptNo`) come from the free
                    `/v1/disclosures/recent` feed or `/v1/disclosures/by-ticker`
                    response. They are not LLM-knowable — agents must always
                    look one up before calling this endpoint.
                    """
            // x-payment-info extension is injected at runtime by
            // X402OpenApiCustomizer (see Operation summary above).
    )
    @ApiResponses({
            @ApiResponse(
                    responseCode = "200",
                    description = "Payment accepted; summary returned.",
                    content = @Content(schema = @Schema(implementation = DisclosureSummaryDto.class))),
            @ApiResponse(
                    responseCode = "402",
                    description = "Payment required — body carries the x402 `accepts` block with wallet, network, amount, and expiry.",
                    content = @Content(mediaType = "application/json")),
            @ApiResponse(
                    responseCode = "404",
                    description = "Unknown receipt number — the DART filing has not been ingested yet.",
                    content = @Content)
    })
    public ResponseEntity<DisclosureSummaryDto> getSummary(
            @Parameter(
                    description = "14-digit DART receipt number, e.g. `20260424900874`. " +
                            "Obtain from `/v1/disclosures/recent` or `/v1/disclosures/by-ticker`.",
                    example = "20260424900874",
                    required = true
            )
            @RequestParam("rcptNo")
            @NotBlank
            @Pattern(regexp = "^[0-9]{14}$",
                    message = "rcptNo must be exactly 14 digits")
            String rcptNo) {
        // Cache hit — the standard 99%+ path once a filing has been
        // paid for at least once. Returns immediately without touching
        // DART or the LLM.
        //
        // Round-16 fix: filter on hasLlmSummary, not mere row presence.
        // Round-15c writes a rule-based classifier stub (summary_en =
        // NULL) for every ingested filing, so `findById` is now almost
        // always present; a bare isPresent() check used to short-circuit
        // and return the stub with a null summaryEn — the customer paid
        // for an empty summary. A stub must fall through to generation.
        // Round-18: the metadata row is now loaded on the cache-hit path
        // too, because the paid response carries the company identity
        // (Korean + English name, English filing-type label). One extra
        // primary-key lookup on an already-paid request; the alternative
        // was shipping a summary that never names the company.
        Optional<Disclosure> disclosure = disclosureRepository.findById(rcptNo);
        Optional<DisclosureSummary> cached = summaryRepository.findById(rcptNo)
                .filter(DisclosureSummary::hasLlmSummary);
        if (cached.isPresent()) {
            return ResponseEntity.ok(
                    DisclosureSummaryDto.from(cached.get(), disclosure.orElse(null)));
        }

        // Cache miss — first paid call for this rcpt_no globally.
        // Verify the disclosure exists in our DB before incurring an
        // LLM call. If we don't have the metadata, an LLM call would
        // fail anyway — and 404 is the right shape here regardless of
        // whether the rcpt_no is actually valid at DART (caller used
        // a stale or bogus number).
        if (disclosure.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        // Synchronous lazy generation. The single-flight Redis lock
        // inside SummaryService guarantees exactly one LLM call per
        // rcpt_no even under concurrent paid requests; subsequent
        // racers either skip (lock held) or hit the cache by the time
        // they re-query below.
        try {
            summaryService.summarize(rcptNo);
        } catch (Exception e) {
            // SummaryService swallows recoverable errors and records
            // an audit_failure row. An exception escaping here is a
            // wiring bug or a config-level problem; surface as 500 so
            // settlement-on-2xx does NOT charge the caller.
            throw e;
        }
        // Round-16: filter on hasLlmSummary here too. After summarize()
        // the row always exists (a stub at minimum), so a bare findById
        // would 200 with a null summaryEn whenever generation failed.
        // Only return 200 when the LLM summary is actually present;
        // otherwise 503 keeps settlement off so the caller is not
        // charged for an empty product.
        return summaryRepository.findById(rcptNo)
                .filter(DisclosureSummary::hasLlmSummary)
                .map(s -> DisclosureSummaryDto.from(s, disclosure.get()))
                .map(ResponseEntity::ok)
                .orElseGet(() -> {
                    // Generation failed (audit_failure row written by
                    // SummaryService) — the stub, if any, still has a
                    // null summaryEn. Returning 503 keeps settlement
                    // off — the caller may retry without paying twice.
                    paidSummaryQualityMonitor.recordDegraded("summary", 1);
                    return ResponseEntity
                            .status(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE)
                            .build();
                });
    }
}
