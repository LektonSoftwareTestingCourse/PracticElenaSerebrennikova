package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LimitUsageRepositoryIT {
    private static final LocalDate DATE = LocalDate.of(2026, 1, 15);

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository repository;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate transactions;
    private String pan;

    @BeforeEach
    void cleanDatabase() {
        transactions = new TransactionTemplate(transactionManager);
        jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE");
        pan = "400000" + String.format("%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }

    @Test
    void shouldInsertFirstUsage() {
        assertThat(upsert(DATE, "100", "1000", "5000")).isEqualTo(1);
        assertUsage(DATE, "100", "100");
    }

    @Test
    void shouldIncrementExistingUsageWithoutDuplicates() {
        upsert(DATE, "100", "1000", "5000");

        assertThat(upsert(DATE, "250", "1000", "5000")).isEqualTo(1);

        assertUsage(DATE, "350", "350");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM limit_usage WHERE pan = ?", Long.class, pan)).isEqualTo(1L);
    }

    @Test
    void shouldAcceptExactDailyLimitAndRejectNextUnitWithoutChangingState() {
        upsert(DATE, "750", "1000", "5000");
        assertThat(upsert(DATE, "250", "1000", "5000")).isEqualTo(1);
        assertUsage(DATE, "1000", "1000");

        assertThat(upsert(DATE, "1", "1000", "5000")).isZero();

        assertUsage(DATE, "1000", "1000");
    }

    @Test
    void shouldRejectFirstInsertAboveDailyLimit() {
        assertThat(upsert(DATE, "1001", "1000", "5000")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM limit_usage WHERE pan = ?", Long.class, pan)).isZero();
    }

    @Test
    void shouldCarryMonthlyUsageAcrossDaysAndRejectMonthlyOverflow() {
        upsert(DATE.minusDays(1), "700", "1000", "1000");

        assertThat(upsert(DATE, "300", "1000", "1000")).isEqualTo(1);
        assertUsage(DATE, "300", "1000");
        assertThat(upsert(DATE, "1", "1000", "1000")).isZero();
        assertThat(upsert(DATE.plusDays(1), "1", "1000", "1000")).isZero();

        assertUsage(DATE, "300", "1000");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM limit_usage WHERE pan = ?", Long.class, pan)).isEqualTo(2L);
    }

    private int upsert(LocalDate date, String amount, String daily, String monthly) {
        return transactions.execute(status -> repository.upsertLimitUsage(pan, date,
                new BigDecimal(amount), new BigDecimal(daily), new BigDecimal(monthly)));
    }

    private void assertUsage(LocalDate date, String daily, String monthly) {
        LimitUsage actual = transactions.execute(status -> repository.findAll().stream()
                .filter(usage -> usage.getPan().equals(pan) && usage.getUsageDate().equals(date))
                .findFirst().orElseThrow());
        assertThat(actual.getDailyAmount()).isEqualByComparingTo(daily);
        assertThat(actual.getMonthlyAmount()).isEqualByComparingTo(monthly);
    }
}
