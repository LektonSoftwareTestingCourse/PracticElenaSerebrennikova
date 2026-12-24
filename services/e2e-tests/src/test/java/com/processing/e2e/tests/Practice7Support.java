package com.processing.e2e.tests;

import io.restassured.config.HttpClientConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;

final class Practice7Support {
    static final String GATEWAY = System.getProperty("e2e.gateway", "http://localhost:8080");
    private static final String POSTGRES = System.getProperty("e2e.postgresContainer", "smp-postgres");
    private static final String RABBIT = System.getProperty("e2e.rabbitContainer", "smp-rabbitmq");

    private Practice7Support() {
    }

    static RequestSpecification http() {
        return given().baseUri(GATEWAY).config(RestAssuredConfig.config()
                .httpClient(HttpClientConfig.httpClientConfig()
                        .setParam("http.connection.timeout", 5_000)
                        .setParam("http.socket.timeout", 75_000)));
    }

    static void waitForStack() {
        await().alias("Gateway and its downstream services are ready")
                .atMost(Duration.ofSeconds(120)).pollInterval(Duration.ofSeconds(2))
                .ignoreExceptions().untilAsserted(() -> {
                    assertEquals(http().get("/health").statusCode(), 200);
                    assertEquals(http().get("/api/cards?limit=1").statusCode(), 200);
                    assertEquals(http().get("/api/transactions/search?limit=1").statusCode(), 200);
                    assertEquals(sql("SELECT count(*) >= 0 FROM limit_usage"), "t");
                    assertEquals(sql("SELECT count(*) >= 0 FROM card_notifications"), "t");
                });
        waitForRabbit();
    }

    static void stopRabbit() {
        docker("stop", "--time", "0", RABBIT);
        assertEquals(docker("inspect", "--format", "{{.State.Running}}", RABBIT), "false");
    }

    static void startRabbit() {
        docker("start", RABBIT);
        waitForRabbit();
    }

    private static void waitForRabbit() {
        await().alias("RabbitMQ accepts AMQP connections").atMost(Duration.ofSeconds(120))
                .pollInterval(Duration.ofSeconds(2)).ignoreExceptions()
                .untilAsserted(() -> docker("exec", RABBIT, "rabbitmq-diagnostics", "-q", "check_port_connectivity"));
    }

    static String sql(String query) {
        String script = "exec psql -X -A -t -v ON_ERROR_STOP=1 -U \"$POSTGRES_USER\" -d \"$POSTGRES_DB\""
                + " <<'PRACTICE7_SQL'\n" + query + ";\nPRACTICE7_SQL\n";
        return dockerWithInput(script, "exec", "-i", POSTGRES, "sh", "-s");
    }

    static Response search(String pan) {
        return http().queryParam("pan", pan).queryParam("limit", 50).get("/api/transactions/search");
    }

    static String rows(String table, String condition) {
        return sql("SELECT COALESCE(json_agg(t), '[]'::json)::text FROM (SELECT * FROM "
                + table + " WHERE " + condition + ") t");
    }

    static String docker(String... arguments) {
        return dockerWithInput("", arguments);
    }

    private static String dockerWithInput(String input, String... arguments) {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(List.of(arguments));
        Path output = null;
        Process process = null;
        try {
            output = Files.createTempFile("practice7-docker-", ".txt");
            process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write(input.getBytes(StandardCharsets.UTF_8));
            }
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Docker command timed out: " + command);
            }
            String text = Files.readString(output, StandardCharsets.UTF_8).trim();
            if (process.exitValue() != 0) {
                throw new IllegalStateException("Docker command failed: " + command + "\n" + text);
            }
            return text;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for Docker", e);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot execute Docker CLI", e);
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            if (output != null) {
                try {
                    Files.deleteIfExists(output);
                } catch (IOException e) {
                    output.toFile().deleteOnExit();
                }
            }
        }
    }
}
