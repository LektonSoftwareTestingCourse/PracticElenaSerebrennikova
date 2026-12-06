package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapper;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = "spring.config.import=")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({CardRepositoryPersistenceAdapter.class, CardExpiryDateMapper.class, CardRepositoryIT.MapperConfig.class})
@Testcontainers
class CardRepositoryIT {
    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository repository;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate transactions;
    private String pan;

    @BeforeEach
    void cleanDatabase() {
        transactions = new TransactionTemplate(transactionManager);
        jdbc.execute("TRUNCATE cards, reservations, reservation_rollbacks, outbox_event, bin_issuers "
                + "RESTART IDENTITY CASCADE");
        pan = "400000" + String.format("%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }

    @Test
    void shouldRoundTripAllCardFieldsThroughCommittedDatabase() {
        Card expected = newCard(CardStatus.ACTIVE);

        transactions.executeWithoutResult(status -> repository.create(expected));

        Card actual = transactions.execute(status -> repository.findByPan(pan).orElseThrow());
        assertThat(actual).usingRecursiveComparison().isEqualTo(expected);
    }

    @Test
    void shouldRejectDuplicateActivePanAndPreserveOriginalCard() {
        Card original = newCard(CardStatus.ACTIVE);
        transactions.executeWithoutResult(status -> repository.create(original));

        assertThatThrownBy(() -> transactions.executeWithoutResult(
                status -> repository.create(newCard(CardStatus.ACTIVE))))
                .isInstanceOf(PanCollisionException.class);

        Card actual = transactions.execute(status -> repository.findByPan(pan).orElseThrow());
        assertThat(actual.id()).isEqualTo(original.id());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cards WHERE pan = ?", Long.class, pan)).isEqualTo(1L);
    }

    @Test
    void shouldAllowReusingPanOfDeletedCard() {
        Card deleted = newCard(CardStatus.DELETED);
        transactions.executeWithoutResult(status -> repository.create(deleted));
        Card replacement = newCard(CardStatus.ACTIVE);

        transactions.executeWithoutResult(status -> repository.create(replacement));

        assertThat(jdbc.queryForList("SELECT status FROM cards WHERE pan = ?", String.class, pan))
                .containsExactlyInAnyOrder("DELETED", "ACTIVE");
        assertThat(jdbc.queryForObject("SELECT id FROM cards WHERE pan = ? AND status = 'ACTIVE'", UUID.class, pan))
                .isEqualTo(replacement.id());
        assertThat(transactions.execute(status -> repository.findByPan(pan).orElseThrow()).id())
                .isEqualTo(replacement.id());
    }

    @Test
    void shouldApplyAllEightProductionMigrationsToFreshPostgres() {
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank",
                String.class)).containsExactly("5.1", "5.2", "5.3", "5.4", "5.5", "5.6", "5.7", "5.8");
        assertThat(jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = 'uk_cards_pan'", String.class))
                .contains("UNIQUE INDEX", "WHERE", "DELETED");
    }

    private Card newCard(CardStatus status) {
        return new Card(UUID.randomUUID(), pan, "400000", "NAME TEST", YearMonth.of(2035, 12), status,
                "643", new BigDecimal("10000"), new BigDecimal("300000"), new BigDecimal("50000"),
                "ISS001", Instant.parse("2026-01-15T10:00:00Z"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ComponentScan(basePackageClasses = CardPersistenceMapper.class, useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = CardPersistenceMapper.class))
    static class MapperConfig {
    }
}
