package com.dartintel.api.company;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
class CompanyRepositoryIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CompanyRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        repository.saveAndFlush(new Company("0012G0", "00999001", "다비오", "Davio Corp", null, LocalDate.of(2026, 12, 18)));
    }

    @Test
    void linksPreListingFilingsAndLeavesUnlistedFilersAlone() {
        insertFiling("20260915000001", "00999001");
        insertFiling("20260915000002", "00999002");

        assertThat(repository.linkFilingsWithoutTicker()).isEqualTo(1);
        assertThat(repository.fillMissingTickerTags()).isEqualTo(1);

        assertThat(jdbc.queryForObject("SELECT d.ticker || '|' || d.corp_name_eng || '|' || s.ticker_tags "
                + "FROM disclosure d JOIN disclosure_summary s USING (rcpt_no) WHERE rcpt_no = '20260915000001'",
                String.class)).isEqualTo("0012G0|Davio Corp|[\"0012G0\"]");
        assertThat(jdbc.queryForObject("SELECT ticker FROM disclosure WHERE rcpt_no = '20260915000002'",
                String.class)).isNull();
    }

    @Test
    void updatesMarketOnlyWhenItChanges() {
        assertThat(repository.updateMarket("00999001", "KOSDAQ")).isEqualTo(1);
        assertThat(repository.updateMarket("00999001", "KOSDAQ")).isZero();
    }

    private void insertFiling(String rcptNo, String corpCode) {
        jdbc.update("INSERT INTO disclosure (rcpt_no, corp_code, corp_name, report_nm, flr_nm, rcept_dt) "
                + "VALUES (?, ?, 'n', 'r', 'f', DATE '2026-09-15')", rcptNo, corpCode);
        jdbc.update("INSERT INTO disclosure_summary (rcpt_no, importance_score, event_type, model_used, "
                + "input_tokens, output_tokens, cost_usd) VALUES (?, 1, 'OTHER', 'rule-v1', 0, 0, 0)", rcptNo);
    }
}
