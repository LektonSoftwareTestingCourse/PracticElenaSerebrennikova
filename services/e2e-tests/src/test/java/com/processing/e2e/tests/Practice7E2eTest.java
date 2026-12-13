package com.processing.e2e.tests;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.restassured.response.Response;
import org.testng.ITestResult;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;
import org.testng.asserts.SoftAssert;

import java.io.IOException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static com.processing.e2e.tests.Practice7Support.http;
import static com.processing.e2e.tests.Practice7Support.rows;
import static com.processing.e2e.tests.Practice7Support.sql;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertTrue;


@Test(singleThreaded = true)
public class Practice7E2eTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger NEXT_STAN = new AtomicInteger(ThreadLocalRandom.current().nextInt(1_000_000));
    private static final Duration TRACE_TIMEOUT = Duration.ofSeconds(15);
    private static final String RUN_ID = Instant.now().toString().replace(':', '-') + "-" + UUID.randomUUID();
    private final StringBuilder evidence = new StringBuilder();
    private SoftAssert checks;
    private String pan;
    private String stan;
    private String terminalId;
    private String merchantId;
    private boolean rabbitNeedsRecovery;

    @BeforeMethod
    public void prepare(Method method) {
        evidence.setLength(0);
        pan = null;
        checks = new SoftAssert();
        stan = String.format("%06d", Math.floorMod(NEXT_STAN.getAndIncrement(), 1_000_000));
        String unique = UUID.randomUUID().toString().replace("-", "").toUpperCase(java.util.Locale.ROOT);
        terminalId = unique.substring(0, 8);
        merchantId = unique.substring(0, 15);
        note("Scenario", method.getName() + "; time=" + Instant.now() + "; stan=" + stan
                + "; terminalId=" + terminalId + "; merchantId=" + merchantId);
        Practice7Support.waitForStack();
    }

    @Test(description = "SC-001: APPROVED purchase changes balance, reserve, limits and async trace")
    public void purchaseIsApproved() {
        createCard(1_000_000, 5_000_000, 50_000_000);
        Response response = purchase(150_000);
        checkResponse(response, "APPROVED", "00");
        check("1: approval identifiers", () -> {
            assertTrue(response.jsonPath().getString("rrn").matches("\\d{12}"), "RRN format");
            assertTrue(response.jsonPath().getString("authCode").matches("[A-Z0-9]{6}"), "Auth code format");
        });
        checkBalance(850_000);
        checkReservation("RESERVED", 150_000);
        check("2: reservation RRN matches approval", () -> assertEquals(
                sql("SELECT rrn FROM reservations WHERE pan='" + pan + "'"), response.jsonPath().getString("rrn")));
        checkLimits(150_000);
        checkLogged(response, "APPROVED", 150_000);
        checkNotification("CardServiceReserveEvent", response.jsonPath().getString("rrn"));
        checks.assertAll();
    }

    @Test(description = "SC-002: code 51 does not change balance, create reserve or consume limits")
    public void insufficientFundsIsDeclined() {
        createCard(100_000, 5_000_000, 50_000_000);
        Response response = purchase(150_000);
        checkResponse(response, "DECLINED", "51");
        checkDeclineIdentifiers(response);
        checkBalance(100_000);
        checkNoReservations();
        checkLimits(0);
        checkLogged(response, "DECLINED", 150_000);
        checkNoMoneyNotifications();
        checks.assertAll();
    }

    @Test(description = "SC-003: code 61 leaves balance and limit counters unchanged")
    public void exceededLimitIsDeclined() {
        createCard(1_000_000, 100_000, 500_000);
        Response response = purchase(150_000);
        checkResponse(response, "DECLINED", "61");
        checkDeclineIdentifiers(response);
        checkBalance(1_000_000);
        checkNoReservations();
        checkLimits(0);
        checkLogged(response, "DECLINED", 150_000);
        checkNoMoneyNotifications();
        checks.assertAll();
    }

    @Test(description = "SC-004: rollback restores balance once; repeated rollback returns 409")
    public void rollbackIsNotAppliedTwice() {
        createCard(1_000_000, 5_000_000, 50_000_000);
        Response purchase = purchase(150_000);

        assertEquals(purchase.statusCode(), 200, purchase.asString());
        assertEquals(purchase.jsonPath().getString("responseCode"), "00", purchase.asString());
        String rrn = purchase.jsonPath().getString("rrn");
        assertNotNull(rrn, "Successful purchase must have an RRN");
        assertTrue(rrn.matches("\\d{12}"), "Successful purchase must have a valid RRN");
        checkBalance(850_000);

        Response first = rollback(rrn, 150_000);
        check("1: first rollback HTTP", () -> assertEquals(first.statusCode(), 200, first.asString()));
        checkBalance(1_000_000);
        Response repeated = rollback(rrn, 150_000);
        check("1: repeated rollback HTTP", () -> assertEquals(repeated.statusCode(), 409, repeated.asString()));
        checkBalance(1_000_000);
        checkReservation("ROLLED_BACK", 150_000);
        check("2: exactly one refund", () -> {
            assertEquals(sql("SELECT count(*) FROM reservation_rollbacks WHERE pan='" + pan + "'"), "1");
            money(sql("SELECT rollback_amount FROM reservation_rollbacks WHERE pan='" + pan + "'"), 150_000);
        });
        checkLogged(purchase, "APPROVED", 150_000);
        checkNotification("CardServiceReserveEvent", rrn);
        checkNotification("CardServiceRollbackEvent", rrn);

        checks.assertAll();
    }

    @Test(description = "SC-005: failed publication returns 96 and compensates an approved reservation")
    public void publicationFailureRollsBackReservation() {
        createCard(1_000_000, 5_000_000, 50_000_000);
        try {
            rabbitNeedsRecovery = true;
            Practice7Support.stopRabbit();
            note("Fault injection", "RabbitMQ container stopped before POST /api/transactions");
            Response response = purchase(150_000);
            checkResponse(response, "DECLINED", "96");
            checkDeclineIdentifiers(response);
            checkBalance(1_000_000);

            checkReservation("ROLLED_BACK", 150_000);
            check("2: compensation saved", () -> {
                assertEquals(sql("SELECT count(*) FROM reservation_rollbacks WHERE pan='" + pan + "'"), "1");
                money(sql("SELECT rollback_amount FROM reservation_rollbacks WHERE pan='" + pan + "'"), 150_000);
            });
            checkNoLoggedTransaction();
        } finally {
            Practice7Support.startRabbit();
            rabbitNeedsRecovery = false;
            note("Recovery", "RabbitMQ restarted and AMQP port is ready");
        }

        checkNoLoggedTransaction();
        checks.assertAll();
    }

    private void createCard(long balance, long daily, long monthly) {
        Map<String, Object> body = Map.of("bin", "400000", "cardholderName", "PRACTICE SEVEN TEST",
                "currencyCode", "643", "initialBalance", balance, "dailyLimit", daily, "monthlyLimit", monthly);
        Response response = http().contentType("application/json").body(body).post("/api/cards");
        recordResponse("Create card", response);
        assertEquals(response.statusCode(), 201, response.asString());
        pan = response.jsonPath().getString("pan");
        assertNotNull(pan, "PAN must be returned");
        assertTrue(pan.matches("\\d{16}"), "PAN must be 16 digits");
        assertEquals(response.jsonPath().getString("status"), "ACTIVE");
        money(response.jsonPath().getString("availableBalance"), balance);
        note("Initial limits", rows("limit_usage", "pan='" + pan + "'"));
        assertEquals(sql("SELECT count(*) FROM reservations WHERE pan='" + pan + "'"), "0");
    }

    private Response purchase(long amount) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mti", "0100");
        body.put("stan", stan);
        body.put("pan", pan);
        body.put("processingCode", "000000");
        body.put("amount", amount);
        body.put("currencyCode", "643");
        body.put("transmissionDateTime", Instant.now().toString());
        body.put("terminalId", terminalId);
        body.put("terminalType", "POS");
        body.put("merchantId", merchantId);
        body.put("mcc", "5411");
        body.put("acquirerId", "ACQ001");
        body.put("issuerId", "ISS001");
        note("Purchase request (amounts in kopecks)", JSON.valueToTree(body).toPrettyString());
        Response response = http().contentType("application/json").body(body).post("/api/transactions");
        recordResponse("Purchase response", response);
        return response;
    }

    private Response rollback(String rrn, long amount) {
        Map<String, Object> body = Map.of("pan", pan, "rrn", rrn, "amount", amount);
        note("Rollback request", JSON.valueToTree(body).toPrettyString());
        Response response = http().contentType("application/json").body(body).post("/api/cards/" + pan + "/rollback");
        recordResponse("Rollback response", response);
        return response;
    }

    private void checkResponse(Response response, String status, String code) {
        check("1: HTTP status", () -> assertEquals(response.statusCode(), 200, response.asString()));
        check("1: business status", () -> assertEquals(response.jsonPath().getString("status"), status));
        check("1: response code", () -> assertEquals(response.jsonPath().getString("responseCode"), code));
        check("1: STAN", () -> assertEquals(response.jsonPath().getString("stan"), stan));
    }

    private void checkDeclineIdentifiers(Response response) {
        check("1: no approval identifiers for decline", () -> {
            assertEquals(response.jsonPath().getString("rrn"), null);
            assertEquals(response.jsonPath().getString("authCode"), null);
        });
    }

    private void checkBalance(long expected) {
        check("2: available balance = " + expected, () -> {
            Response response = http().get("/api/cards/" + pan);
            recordResponse("Card state", response);
            assertEquals(response.statusCode(), 200, response.asString());
            money(response.jsonPath().getString("availableBalance"), expected);
            money(sql("SELECT available_balance FROM cards WHERE pan='" + pan + "'"), expected);
        });
    }

    private void checkReservation(String status, long amount) {
        check("2: single " + status + " reservation", () -> {
            assertEquals(sql("SELECT count(*) FROM reservations WHERE pan='" + pan + "'"), "1");
            assertEquals(sql("SELECT status FROM reservations WHERE pan='" + pan + "'"), status);
            money(sql("SELECT reservation_amount FROM reservations WHERE pan='" + pan + "'"), amount);
        });
    }

    private void checkNoReservations() {
        check("2: no reservation", () ->
                assertEquals(sql("SELECT count(*) FROM reservations WHERE pan='" + pan + "'"), "0"));
    }

    private void checkLimits(long expected) {
        check("2: daily and monthly usage = " + expected, () -> {
            money(sql("SELECT COALESCE(sum(daily_amount),0) FROM limit_usage WHERE pan='" + pan + "'"), expected);
            money(sql("SELECT COALESCE(max(monthly_amount),0) FROM limit_usage WHERE pan='" + pan + "'"), expected);
            if (expected == 0) {
                assertEquals(rows("limit_usage", "pan='" + pan + "'"), "[]", "No usage rows for a fresh declined card");
            }
        });
    }

    private void checkLogged(Response original, String status, long amount) {
        check("3: transaction delivered to logger", () -> await().atMost(TRACE_TIMEOUT)
                .pollInterval(Duration.ofMillis(300)).untilAsserted(() -> {
                    Response search = Practice7Support.search(pan);
                    assertEquals(search.statusCode(), 200, search.asString());
                    assertEquals(search.jsonPath().getLong("total"), 1L, search.asString());
                    assertEquals(search.jsonPath().getString("transactions[0].pan"), pan);
                    assertEquals(search.jsonPath().getString("transactions[0].stan"), stan);
                    assertEquals(search.jsonPath().getString("transactions[0].terminalId"), terminalId);
                    assertEquals(search.jsonPath().getString("transactions[0].merchantId"), merchantId);
                    assertEquals(search.jsonPath().getString("transactions[0].status"), status);
                    assertEquals(search.jsonPath().getString("transactions[0].rrn"), original.jsonPath().getString("rrn"));
                    assertEquals(search.jsonPath().getString("transactions[0].authCode"),
                            original.jsonPath().getString("authCode"));
                    money(search.jsonPath().getString("transactions[0].amount"), amount);
                    assertEquals(sql("SELECT count(*) FROM transactions WHERE pan='" + pan + "'"), "1");
                }));
    }

    private void checkNotification(String type, String rrn) {
        check("3: notification " + type, () -> await().atMost(TRACE_TIMEOUT)
                .pollInterval(Duration.ofMillis(500)).untilAsserted(() ->
                        assertEquals(sql("SELECT count(*) FROM card_notifications WHERE payload->>'pan'='" + pan
                                + "' AND payload->>'rrn'='" + rrn + "' AND event_type='" + type + "'"), "1")));
    }

    private void checkNoMoneyNotifications() {
        check("3: decline produces no reserve or rollback notifications", () -> await()
                .during(Duration.ofSeconds(5)).atMost(TRACE_TIMEOUT).pollInterval(Duration.ofMillis(500))
                .untilAsserted(() -> assertEquals(sql("SELECT count(*) FROM card_notifications WHERE payload->>'pan'='"
                        + pan + "' AND event_type IN ('CardServiceReserveEvent','CardServiceRollbackEvent')"), "0")));
    }

    private void checkNoLoggedTransaction() {
        check("3: no transaction after failed publication (5 second observation)", () -> await()
                .during(Duration.ofSeconds(5)).atMost(TRACE_TIMEOUT).pollInterval(Duration.ofMillis(500))
                .untilAsserted(() -> {
                    Response response = Practice7Support.search(pan);
                    assertEquals(response.statusCode(), 200, response.asString());
                    assertEquals(response.jsonPath().getLong("total"), 0L, response.asString());
                    assertEquals(sql("SELECT count(*) FROM transactions WHERE pan='" + pan + "'"), "0");
                }));
    }

    private void check(String label, Runnable assertion) {
        try {
            assertion.run();
            note("PASS", label);
        } catch (AssertionError | RuntimeException e) {
            note("FAIL", label + "\n" + e);
            checks.fail(label, e);
        }
    }

    private static void money(String actual, long expected) {
        assertNotNull(actual, "Monetary value is missing");
        assertEquals(new BigDecimal(actual).compareTo(BigDecimal.valueOf(expected)), 0,
                "Expected " + expected + " kopecks, got " + actual);
    }

    private void recordResponse(String label, Response response) {
        note(label, "HTTP " + response.statusCode() + "\n" + response.asString());
    }

    private void note(String label, String value) {
        evidence.append("\n## ").append(label).append('\n').append(value).append('\n');
    }

    @AfterMethod(alwaysRun = true)
    public void saveEvidence(ITestResult result) throws IOException {
        try {
            if (rabbitNeedsRecovery) {
                Practice7Support.startRabbit();
                rabbitNeedsRecovery = false;
            }
        } finally {
            if (pan != null) {
                for (String table : List.of("cards", "reservations", "reservation_rollbacks", "limit_usage", "transactions")) {
                    capture(table, () -> rows(table, "pan='" + pan + "'"));
                }
                capture("Notifications", () -> rows("card_notifications", "payload->>'pan'='" + pan + "'"));
                capture("Outbox", () -> rows("outbox_event", "payload::jsonb->>'pan'='" + pan + "'"));
                capture("Logger search", () -> Practice7Support.search(pan).asString());
            }
            note("TestNG result", "status=" + result.getStatus() + "; error=" + result.getThrowable());
            Path directory = Path.of("target", "practice-7", RUN_ID);
            Files.createDirectories(directory);
            Path file = directory.resolve(result.getMethod().getMethodName() + ".txt");
            Files.writeString(file, evidence.toString());
            System.out.println("Practice 7 evidence: " + file.toAbsolutePath());
        }
    }

    private void capture(String label, java.util.function.Supplier<String> supplier) {
        try {
            note(label, supplier.get());
        } catch (RuntimeException e) {
            note(label + " capture failed", e.toString());
        }
    }
}
