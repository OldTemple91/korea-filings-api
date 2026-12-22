package com.dartintel.api.summarization;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * All write methods use {@code Propagation.REQUIRES_NEW} so the
 * audit-first-commit invariant holds regardless of caller. The
 * {@link SummaryService#summarize} pattern is:
 *
 * <ol>
 *   <li>Run the LLM call.</li>
 *   <li>Commit a row to {@code llm_audit} (success or failure).</li>
 *   <li>If success, commit the {@code disclosure_summary} row in a
 *       SECOND transaction.</li>
 * </ol>
 *
 * Without {@code REQUIRES_NEW}, a future caller that wraps
 * {@code summarize} in its own transaction would silently turn both
 * writes into a single atomic commit — meaning a downstream summary
 * insert failure would also roll back the audit row, erasing the
 * record that the LLM provider was paid. {@code REQUIRES_NEW}
 * guarantees the audit commit lands on the wire before
 * {@code recordSummary} runs.
 */
@Component
@RequiredArgsConstructor
public class SummaryWriter {

    private final DisclosureSummaryRepository summaryRepository;
    private final LlmAuditRepository auditRepository;

    /**
     * "Has an LLM-generated summary been written for this rcpt_no?"
     * — the semantic the lazy-summarisation flow in
     * {@link SummaryService} needs. A round-15c classifier row
     * (importance / event type / tags from rules, but no English
     * summary text) deliberately returns {@code false} so the LLM
     * still runs on the first paid call and overlays the classifier
     * fields with refined LLM output via
     * {@link DisclosureSummary#overlayLlmSummary}.
     */
    @Transactional(readOnly = true)
    public boolean summaryExists(String rcptNo) {
        return summaryRepository.findById(rcptNo)
                .map(DisclosureSummary::hasLlmSummary)
                .orElse(false);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordAuditSuccess(String rcptNo, SummaryEnvelope env, String promptHash) {
        auditRepository.save(LlmAudit.success(
                rcptNo,
                env.model(),
                promptHash,
                env.inputTokens(),
                env.outputTokens(),
                (int) env.latencyMs(),
                env.costUsd()
        ));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordAuditFailure(String rcptNo, String model, String promptHash, int latencyMs, String error) {
        auditRepository.save(LlmAudit.failure(rcptNo, model, promptHash, latencyMs, error));
    }

    /** Soft cap for {@code summary_en} — column is TEXT (V8) but the
     *  prompt asks for ≤ 400 chars, so a model that ignores the
     *  instruction lands here as a hard ceiling. 800 leaves room for
     *  legitimate complex filings while keeping the response body
     *  agent-friendly. */
    private static final int SUMMARY_EN_MAX = 800;
    private static final int EVENT_TYPE_MAX = 50;

    /**
     * Monotonic version of the LLM prompt. Bump when the prompt body
     * changes in a way that should invalidate previously-generated
     * summaries (new fields, schema change, materially different
     * tone). The retry scheduler can scope re-summarisation to rows
     * with {@code prompt_version < current} without nuking the whole
     * cache.
     *
     * <p>1 — original v1.1 prompt (filing metadata only).
     * <p>Future: 2 — v1.2 prompt with keyFacts extraction.
     */
    static final short PROMPT_VERSION = 1;

    /**
     * Persists an LLM-generated summary for {@code rcptNo}. When a
     * round-15c classifier row already exists for the same key
     * (every freshly-ingested filing from 2026-05-29 onward), the
     * existing row is updated in place via
     * {@link DisclosureSummary#overlayLlmSummary} — preserves
     * {@code generated_at} and lets the LLM refine the classifier's
     * initial importance / event-type estimate. When no row exists
     * (legacy rcpt_nos from before round-15c shipped), a fresh row
     * is inserted with the same shape the pre-15c code wrote.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordSummary(String rcptNo, SummaryEnvelope env, String ticker) {
        SummaryResult r = env.result();
        // Round-18f: tickerTags is DETERMINISTIC — always the ticker the
        // ingestion pipeline resolved from DART's corp_code, never the
        // LLM's guess. The first live paid verification (payment_log
        // id 26) returned tickerTags ["028260" = Samsung C&T] for a
        // Samsung Biologics [207940] filing, and a corpus audit found
        // 3,504 of 6,563 LLM rows (53%) carrying a hallucinated or
        // empty ticker where the DB knew the right one. V17 repairs
        // the stored rows; this stops new contamination at the source.
        List<String> tickerTags = ticker != null && !ticker.isBlank()
                ? List.of(ticker)
                : List.of();
        DisclosureSummary existing = summaryRepository.findById(rcptNo).orElse(null);
        if (existing != null) {
            existing.overlayLlmSummary(
                    truncate(r.summaryEn(), SUMMARY_EN_MAX),
                    Math.clamp(r.importanceScore(), 1, 10),
                    eventType(r),
                    nullSafe(r.sectorTags()),
                    tickerTags,
                    nullSafe(r.actionableFor()),
                    env.model(),
                    env.inputTokens(),
                    env.outputTokens(),
                    env.costUsd(),
                    PROMPT_VERSION
            );
            summaryRepository.save(existing);
            return;
        }
        summaryRepository.save(new DisclosureSummary(
                rcptNo,
                truncate(r.summaryEn(), SUMMARY_EN_MAX),
                Math.clamp(r.importanceScore(), 1, 10),
                eventType(r),
                nullSafe(r.sectorTags()),
                tickerTags,
                nullSafe(r.actionableFor()),
                env.model(),
                env.inputTokens(),
                env.outputTokens(),
                env.costUsd(),
                PROMPT_VERSION
        ));
    }

    /** Generation is deterministic, so a value the column rejects would fail on every retry. */
    private static String eventType(SummaryResult r) {
        if (r.eventType() == null || r.eventType().isBlank()) {
            return "OTHER";
        }
        return truncate(r.eventType(), EVENT_TYPE_MAX);
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static List<String> nullSafe(List<String> in) {
        return in != null ? in : List.of();
    }
}
