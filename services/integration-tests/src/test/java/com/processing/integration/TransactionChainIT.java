package com.processing.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.processing.common.dto.authorization.AuthorizationRequest;
import com.processing.common.dto.authorization.AuthorizationResponse;
import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class TransactionChainIT {
    private static final Network NETWORK = Network.newNetwork();
    private static final String PROBE_QUEUE = "practice-6-transaction-probe";
    private static final Instant TRANSMISSION_TIME = Instant.parse("2026-01-15T10:00:00Z");

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK).withNetworkAliases("postgres");
    @Container
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3.13-management")
            .withNetwork(NETWORK).withNetworkAliases("rabbit");
    @Container
    static GenericContainer<?> wiremock = new GenericContainer<>("wiremock/wiremock:3.13.2")
            .withNetwork(NETWORK).withNetworkAliases("external-stubs").withExposedPorts(8080)
            .waitingFor(Wait.forHttp("/__admin/mappings"));
    @Container
    static GenericContainer<?> cards = service("card-management", "cards")
            .dependsOn(postgres, rabbit);
    @Container
    static GenericContainer<?> authorization = service("authorization", "authorization")
            .withEnv("CARD_MGMT_URL", "http://cards:8080")
            .withEnv("BIN_LOOKUP_URL", "http://external-stubs:8080")
            .dependsOn(cards, wiremock);
    @Container
    static GenericContainer<?> logger = service("transaction-logger", "logger")
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true")
            .dependsOn(cards);
    @Container
    static GenericContainer<?> switchService = service("switch", "switch")
            .withEnv("AUTH_URL", "http://authorization:8080")
            .withEnv("LOGGER_URL", "http://logger:8080")
            .withEnv("MERCHANT_URL", "http://external-stubs:8080")
            .dependsOn(authorization, logger);

    private static CachingConnectionFactory connectionFactory;
    private static RabbitAdmin admin;
    private static RabbitTemplate template;
    private static JdbcTemplate jdbc;
    private static RestClient stubs;
    private String pan;
    private String stan;

    @BeforeAll
    static void connectToInfrastructure() {
        jdbc = new JdbcTemplate(new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()));
        connectionFactory = new CachingConnectionFactory(rabbit.getHost(), rabbit.getAmqpPort());
        connectionFactory.setUsername(rabbit.getAdminUsername());
        connectionFactory.setPassword(rabbit.getAdminPassword());
        admin = new RabbitAdmin(connectionFactory);
        template = new RabbitTemplate(connectionFactory);
        SimpleMessageConverter converter = new SimpleMessageConverter();
        converter.setAllowedListPatterns(List.of("com.processing.common.dto.transactionlogger.*",
                "java.lang.*", "java.util.*", "java.math.*", "java.time.*"));
        template.setMessageConverter(converter);
        admin.declareQueue(new Queue(PROBE_QUEUE, false));
        admin.declareBinding(new Binding(PROBE_QUEUE, Binding.DestinationType.QUEUE,
                "smp.transactions", "transaction.log", null));
        stubs = RestClient.create("http://" + wiremock.getHost() + ":" + wiremock.getMappedPort(8080));
    }

    @BeforeEach
    void prepareIsolatedFixture() {
        admin.purgeQueue("transaction-log");
        admin.purgeQueue("transaction-log-dlq");
        admin.purgeQueue(PROBE_QUEUE);
        jdbc.execute("TRUNCATE transactions, limit_usage, cards, reservations, reservation_rollbacks, "
                + "outbox_event, bin_issuers RESTART IDENTITY CASCADE");
        stubs.post().uri("/__admin/reset").retrieve().toBodilessEntity();
        stub("GET", "/api/bin/400000", Map.of("bin", "400000", "issuerId", "ISS001", "issuerName", "Test Bank"));
        stub("POST", "/api/simulator/merchant/fee", Map.of("acquirerFee", 2));
        long key = ThreadLocalRandom.current().nextLong(10_000_000_000L);
        pan = "400000" + String.format("%010d", key);
        stan = String.format("%06d", key % 1_000_000);
        jdbc.update("INSERT INTO cards (id, pan, bin, cardholder_name, expiry_date, status, currency_code, "
                        + "daily_limit, monthly_limit, available_balance, issuer_id, created_at) "
                        + "VALUES (?, ?, '400000', 'NAME TEST', '1235', 'ACTIVE', '643', 10000, 300000, "
                        + "50000, 'ISS001', CURRENT_TIMESTAMP)", UUID.randomUUID(), pan);
    }

    @Test
    void shouldApproveAndPersistTransactionAcrossRealServicesDatabaseAndBroker() {
        AuthorizationRequest request = new AuthorizationRequest("0100", stan, pan, "000000",
                new BigDecimal("100"), "643", TRANSMISSION_TIME, "TERM0001", "POS", "MERCH0000000001",
                "5411", "ACQ001", "ISS001");

        AuthorizationResponse response = RestClient.create("http://" + switchService.getHost() + ":"
                        + switchService.getMappedPort(8080)).post().uri("/api/internal/route")
                .body(request).retrieve().body(AuthorizationResponse.class);

        assertThat(response).isNotNull();
        assertThat(response.status()).isEqualTo("APPROVED");
        assertThat(response.responseCode()).isEqualTo("00");
        assertThat(response.rrn()).matches("\\d{12}");
        assertThat(jdbc.queryForObject("SELECT daily_amount FROM limit_usage WHERE pan = ? AND usage_date = ?",
                BigDecimal.class, pan, LocalDate.of(2026, 1, 15))).isEqualByComparingTo("100");
        assertThat(jdbc.queryForObject("SELECT monthly_amount FROM limit_usage WHERE pan = ?",
                BigDecimal.class, pan)).isEqualByComparingTo("100");
        assertThat(jdbc.queryForObject("SELECT reservation_amount FROM reservations WHERE pan = ? AND rrn = ?",
                BigDecimal.class, pan, response.rrn())).isEqualByComparingTo("100");
        assertThat(jdbc.queryForObject("SELECT status FROM reservations WHERE pan = ? AND rrn = ?",
                String.class, pan, response.rrn())).isEqualTo("RESERVED");
        assertThat(jdbc.queryForObject("SELECT available_balance FROM cards WHERE pan = ?", BigDecimal.class, pan))
                .isEqualByComparingTo("49900");

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            assertThat(jdbc.queryForList("SELECT * FROM transactions WHERE rrn = ? AND pan = ?",
                    response.rrn(), pan)).hasSize(1);
            Map<String, Object> logged = jdbc.queryForMap("SELECT * FROM transactions WHERE rrn = ? AND pan = ?",
                    response.rrn(), pan);
            assertThat(logged).containsEntry("stan", stan).containsEntry("status", "APPROVED");
            assertThat((BigDecimal) logged.get("amount")).isEqualByComparingTo("100");
            assertThat((BigDecimal) logged.get("acquiring_fee")).isEqualByComparingTo("2");
        });
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(admin.getQueueInfo(PROBE_QUEUE).getMessageCount()).isEqualTo(1));
        Message published = template.receive(PROBE_QUEUE);
        assertThat(published).isNotNull();
        TransactionRequest event = (TransactionRequest) template.getMessageConverter().fromMessage(published);
        assertThat(event.rrn()).isEqualTo(response.rrn());
        assertThat(event.pan()).isEqualTo(pan);
        assertThat(event.stan()).isEqualTo(stan);
        assertThat(event.status()).isEqualTo(TransactionStatus.APPROVED);
        assertThat(event.amount()).isEqualByComparingTo(request.amount());
        assertThat(jdbc.queryForObject("SELECT id FROM transactions WHERE rrn = ?", UUID.class, response.rrn()))
                .isEqualTo(event.id());
        verifyStubCalled("GET", "/api/bin/400000");
        verifyStubCalled("POST", "/api/simulator/merchant/fee");
    }

    @AfterAll
    static void releaseResources() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
        switchService.stop();
        logger.stop();
        authorization.stop();
        cards.stop();
        wiremock.stop();
        rabbit.stop();
        postgres.stop();
        NETWORK.close();
    }

    private void stub(String method, String url, Map<String, Object> response) {
        stubs.post().uri("/__admin/mappings").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("request", Map.of("method", method, "url", url),
                        "response", Map.of("status", 200, "headers", Map.of("Content-Type", "application/json"),
                                "jsonBody", response))).retrieve().toBodilessEntity();
    }

    private void verifyStubCalled(String method, String url) {
        JsonNode count = stubs.post().uri("/__admin/requests/count")
                .body(Map.of("method", method, "url", url)).retrieve().body(JsonNode.class);
        assertThat(count).isNotNull();
        assertThat(count.path("count").asInt()).isEqualTo(1);
    }

    private static GenericContainer<?> service(String module, String alias) {
        Path jar = Path.of(System.getProperty("services.directory"), module, "target",
                module + "-" + System.getProperty("platform.version") + ".jar");
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("Build the complete integration-tests profile with mvn verify first: " + jar);
        }
        ImageFromDockerfile image = new ImageFromDockerfile()
                .withFileFromPath("app.jar", jar)
                .withDockerfileFromBuilder(builder -> builder.from("eclipse-temurin:21-jre")
                        .copy("app.jar", "/app.jar").entryPoint("java", "-Xmx256m", "-jar", "/app.jar").build());
        return new GenericContainer<>(image).withNetwork(NETWORK).withNetworkAliases(alias)
                .withExposedPorts(8080)
                .withEnv("SERVER_PORT", "8080").withEnv("PORT", "8080")
                .withEnv("POSTGRES_HOST", "postgres").withEnv("POSTGRES_DB", "test")
                .withEnv("POSTGRES_USER", "test").withEnv("POSTGRES_PASSWORD", "test")
                .withEnv("SPRING_RABBITMQ_HOST", "rabbit")
                .withEnv("SPRING_RABBITMQ_USERNAME", "guest").withEnv("SPRING_RABBITMQ_PASSWORD", "guest")
                .withEnv("SPRING_CONFIG_IMPORT", "")
                .waitingFor(Wait.forHttp("/actuator/health").forStatusCode(200))
                .withStartupTimeout(Duration.ofMinutes(2));
    }
}
