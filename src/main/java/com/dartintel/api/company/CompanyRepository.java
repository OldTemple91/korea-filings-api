package com.dartintel.api.company;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface CompanyRepository extends JpaRepository<Company, String> {

    Optional<Company> findByCorpCode(String corpCode);

    @Modifying
    @Query(value = """
            UPDATE company SET market = :market
            WHERE corp_code = :corpCode AND market IS DISTINCT FROM :market
            """, nativeQuery = true)
    int updateMarket(@Param("corpCode") String corpCode, @Param("market") String market);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE disclosure d
               SET ticker = c.ticker,
                   corp_name_eng = COALESCE(d.corp_name_eng, c.name_en)
              FROM company c
             WHERE d.corp_code = c.corp_code
               AND d.ticker IS NULL
            """, nativeQuery = true)
    int linkFilingsWithoutTicker();

    @Modifying
    @Query(value = """
            UPDATE disclosure_summary s
               SET ticker_tags = to_jsonb(ARRAY[d.ticker])
              FROM disclosure d
             WHERE d.rcpt_no = s.rcpt_no
               AND d.ticker IS NOT NULL
               AND s.ticker_tags = CAST('[]' AS jsonb)
            """, nativeQuery = true)
    int fillMissingTickerTags();

    /**
     * Trigram-similarity search against both Korean and English names
     * with an exact-ticker shortcut. Postgres' {@code pg_trgm} GIN index
     * handles the {@code ILIKE %q%} predicates fast even at the full
     * KRX ~2.5k-row table size; the trigram-similarity ordering puts
     * the closest matches first ({@code "Samsung Electronics"} for
     * the query {@code "samsung"} ranks above {@code "Samsung C&T"}).
     *
     * <p>The query intentionally accepts an exact six-digit ticker as
     * input too so a single endpoint serves both name and ticker
     * lookups — the agent does not have to pre-classify its query.
     */
    @Query(value = """
            SELECT * FROM company
            WHERE ticker = :q
               OR name_kr ILIKE '%' || :q || '%'
               OR name_en ILIKE '%' || :q || '%'
            ORDER BY
                CASE WHEN ticker = :q THEN 0 ELSE 1 END,
                GREATEST(
                    similarity(name_kr, :q),
                    similarity(coalesce(name_en, ''), :q)
                ) DESC,
                ticker
            """, nativeQuery = true)
    List<Company> search(@Param("q") String query, Pageable pageable);
}
