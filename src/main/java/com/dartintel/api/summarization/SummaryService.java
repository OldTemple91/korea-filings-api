package com.dartintel.api.summarization;

import com.dartintel.api.ingestion.DartClient;
import com.dartintel.api.ingestion.DartDocumentAbsentException;
import com.dartintel.api.ingestion.DartDocumentParser;
import com.dartintel.api.ingestion.Disclosure;
import com.dartintel.api.ingestion.DisclosureRepository;
import com.dartintel.api.observability.OperatorAlerter;
import com.dartintel.api.summarization.classifier.ComplexityClassifier;
import com.dartintel.api.summarization.llm.LlmClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Optional;

/**
 * Generates AI summaries for DART disclosures.
 *
 * <h3>Single-flight invariant (P1 TOCTOU defence)</h3>
 *
 * Multiple consumers (the standing {@link
 * com.dartintel.api.summarization.job.SummaryJobConsumer}, the retry
 * scheduler, an ad-hoc backfill) can race on the same {@code rcptNo}:
 * each one runs {@link SummaryWriter#summaryExists} as its own
 * read-only transaction, both see "no summary yet", both call the
 * LLM, both write — duplicating the LLM cost and risking unique
 * constraint violations on the second write.
 *
 * <p>A Redis {@code SETNX} per-rcptNo lock around the LLM call shuts
 * the race: only one consumer can hold the lock for a given
 * {@code rcptNo} at a time, and the lock has a TTL that exceeds the
 * configured Gemini read timeout so the lock never outlives the
 * useful work it protects. Subsequent consumers see the lock, log
 * skip, and exit cleanly without paying for a redundant LLM run.
 *
 * <p>A successful audit row without a summary row does not block a
 * retry: the text may have been cleared on purpose, or its insert may
 * have failed. A repeat costs a fraction of a cent, while skipping would
 * leave the filing unsellable.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SummaryService {

    /** Redis key prefix for the per-rcptNo summarisation single-flight lock. */
    static final String LOCK_PREFIX = "summary_inflight:";
    /** Lock TTL — must exceed the configured Gemini read timeout. */
    static final Duration LOCK_TTL = Duration.ofMinutes(2);
    /** A new filing is listed before its document can be downloaded. */
    static final int DAYS_UNTIL_BODY_IS_FINAL = 3;
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    private final DisclosureRepository disclosureRepository;
    private final SummaryWriter writer;
    private final ComplexityClassifier classifier;
    private final LlmClient llmClient;
    private final StringRedisTemplate redisTemplate;
    private final DartClient dartClient;
    private final DartDocumentParser documentParser;
    private final OperatorAlerter alerter;

    public void summarize(String rcptNo) {
        Optional<Disclosure> opt = disclosureRepository.findById(rcptNo);
        if (opt.isEmpty()) {
            log.warn("summarize: unknown rcpt_no={}", rcptNo);
            return;
        }
        if (writer.summaryExists(rcptNo)) {
            log.debug("summarize: skip {} (already summarized)", rcptNo);
            return;
        }
        // Single-flight lock — only one consumer per rcpt_no may invoke
        // the LLM at any time. A second consumer that loses the SETNX
        // race exits without re-paying. The TTL guards against a stuck
        // consumer holding the lock forever.
        String lockKey = LOCK_PREFIX + rcptNo;
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(lockKey, "1", LOCK_TTL);
        if (!Boolean.TRUE.equals(acquired)) {
            log.debug("summarize: skip {} (another consumer is in-flight)", rcptNo);
            return;
        }

        try {
            doSummarize(rcptNo, opt.get());
        } finally {
            redisTemplate.delete(lockKey);
        }
    }

    private void doSummarize(String rcptNo, Disclosure d) {
        // Body fetch + parse runs OUTSIDE any DB transaction so a slow
        // DART download or a tripped dart-document breaker doesn't pin
        // a Hikari connection. The body is persisted via a separate
        // small REQUIRES_NEW transaction in saveBodyIfMissing(...) so
        // a later LLM failure doesn't erase the body cache row.
        String body;
        try {
            body = ensureBody(d);
        } catch (RuntimeException e) {
            // Summaries are cached forever, so a title-only one must not be
            // stored because of a passing outage. No summary means 503.
            log.warn("summarize: rcpt_no={} body not available yet, not summarising: {}", rcptNo, e.getMessage());
            alerter.alert("summary-failed", "Filing body unavailable for " + rcptNo + ", caller got an uncharged 503.");
            return;
        }

        DisclosureContext ctx = new DisclosureContext(
                d.getRcptNo(),
                d.getCorpCode(),
                d.getCorpName(),
                d.getCorpNameEng(),
                d.getReportNm(),
                d.getRceptDt(),
                d.getRm(),
                body
        );
        Complexity complexity = classifier.classify(d.getReportNm());
        log.debug("summarize: rcpt_no={} complexity={} hasBody={} bodyChars={}",
                rcptNo, complexity, ctx.hasBody(), body == null ? 0 : body.length());

        String promptHash = sha256(buildPromptDigest(ctx));
        long start = System.currentTimeMillis();
        try {
            SummaryEnvelope env = llmClient.summarize(ctx);
            // Audit row commits first (REQUIRES_NEW) so a downstream
            // summary-insert failure never erases the record that the
            // LLM provider was paid.
            writer.recordAuditSuccess(rcptNo, env, promptHash);
            writer.recordSummary(rcptNo, env, d.getTicker());
            log.info("summarize: rcpt_no={} cost=${} latency={}ms hasBody={}",
                    rcptNo, env.costUsd(), env.latencyMs(), ctx.hasBody());
        } catch (Exception e) {
            int elapsedMs = (int) (System.currentTimeMillis() - start);
            String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            writer.recordAuditFailure(rcptNo, llmClient.modelId(), promptHash, elapsedMs, errMsg);
            log.error("summarize: rcpt_no={} failed in {}ms: {}", rcptNo, elapsedMs, errMsg);
            alerter.alert("summary-failed", "Summary generation failed for " + rcptNo + " (" + describe(e)
                    + "), caller got an uncharged 503. 402 means the Gemini credits ran out.");
        }
    }

    /**
     * Returns the filing body, fetching it from DART and caching it in
     * {@code disclosure.body} on first use.
     *
     * <p>Returns {@code null} only when there will never be a usable body
     * (image-only archive, above the size cap, or still missing days after
     * filing); the summary is then written from the title. Failures that
     * may pass are thrown.
     */
    String ensureBody(Disclosure d) {
        if (d.getBody() != null && !d.getBody().isBlank()) {
            return d.getBody();
        }
        byte[] zipBytes;
        try {
            zipBytes = dartClient.fetchDocument(d.getRcptNo());
        } catch (DartDocumentAbsentException e) {
            boolean recent = d.getRceptDt().isAfter(LocalDate.now(KST).minusDays(DAYS_UNTIL_BODY_IS_FINAL));
            if (e.mayAppearLater() && recent) {
                throw e;
            }
            log.info("ensureBody: rcpt_no={} has no usable body, using the title only: {}",
                    d.getRcptNo(), e.getMessage());
            return null;
        }
        String parsed = documentParser.parse(zipBytes);
        if (parsed == null || parsed.isBlank()) {
            log.info("ensureBody: rcpt_no={} document has no text, using the title only", d.getRcptNo());
            return null;
        }
        saveBodyIfMissing(d.getRcptNo(), parsed);
        return parsed;
    }

    /** Status or type only: exception messages can carry the request URL. */
    private static String describe(Exception e) {
        if (e instanceof WebClientResponseException response) {
            return "HTTP " + response.getStatusCode().value();
        }
        return e.getClass().getSimpleName();
    }

    /**
     * Persist the parsed body in its own small transaction so the
     * body row commits even if the subsequent LLM call fails. A
     * second paid call for the same rcpt_no then short-circuits the
     * body fetch via {@link Disclosure#getBody()} — already in the
     * cache after the first attempt's body fetch, even though the
     * first attempt's LLM run errored out.
     */
    @Transactional
    public void saveBodyIfMissing(String rcptNo, String body) {
        disclosureRepository.findById(rcptNo).ifPresent(row -> {
            if (row.getBody() == null || row.getBody().isBlank()) {
                row.setBody(body);
                disclosureRepository.save(row);
            }
        });
    }

    private static String buildPromptDigest(DisclosureContext c) {
        return c.rcptNo() + "|" + c.corpName() + "|" + c.reportNm() + "|" + c.rceptDt();
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
