package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PoisonMessageIT.BrokerTestConfig.class)
@Testcontainers
class PoisonMessageIT {
    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    @Container
    @ServiceConnection
    static RabbitMQContainer rabbit = new RabbitMQContainer("rabbitmq:3.13-management");

    @Autowired
    private RabbitTemplate template;
    @Autowired
    private RabbitAdmin admin;
    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void cleanDatabaseAndQueues() {
        admin.purgeQueue(RabbitMQConfig.QUEUE);
        admin.purgeQueue(RabbitMQConfig.DLQ_QUEUE);
        jdbc.execute("TRUNCATE transactions RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldDeadLetterMalformedMessageAndContinueProcessingValidEvents() {
        String messageId = UUID.randomUUID().toString();
        byte[] body = ("{broken-json:" + messageId).getBytes(StandardCharsets.UTF_8);
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setMessageId(messageId);

        template.send(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, new Message(body, properties));

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(admin.getQueueInfo(RabbitMQConfig.DLQ_QUEUE).getMessageCount()).isEqualTo(1));
        Message dead = template.receive(RabbitMQConfig.DLQ_QUEUE);
        assertThat(dead).isNotNull();
        assertThat(dead.getBody()).isEqualTo(body);
        assertThat(dead.getMessageProperties().getMessageId()).isEqualTo(messageId);
        List<Map<String, ?>> deaths = dead.getMessageProperties().getXDeathHeader();
        assertThat(deaths).hasSize(1);
        assertThat(deaths.getFirst().get("reason")).isEqualTo("rejected");
        assertThat(deaths.getFirst().get("count")).isEqualTo(1L);
        assertThat(deaths.getFirst().get("queue")).isEqualTo(RabbitMQConfig.QUEUE);
        assertThat(admin.getQueueInfo(RabbitMQConfig.QUEUE).getMessageCount()).isZero();

        TransactionRequest valid = approvedTransaction();
        template.convertAndSend(RabbitMQConfig.EXCHANGE, RabbitMQConfig.ROUTING_KEY, valid);

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() -> {
            assertThat(jdbc.queryForList("SELECT id FROM transactions WHERE id = ?", UUID.class, valid.id()))
                    .containsExactly(valid.id());
            assertThat(jdbc.queryForObject("SELECT rrn FROM transactions WHERE id = ?", String.class, valid.id()))
                    .isEqualTo(valid.rrn());
            assertThat(jdbc.queryForObject("SELECT status FROM transactions WHERE id = ?", String.class, valid.id()))
                    .isEqualTo("APPROVED");
        });
        assertThat(admin.getQueueInfo(RabbitMQConfig.DLQ_QUEUE).getMessageCount()).isZero();
    }

    private TransactionRequest approvedTransaction() {
        long key = ThreadLocalRandom.current().nextLong(1_000_000_000L);
        return new TransactionRequest(UUID.randomUUID(), "0100", String.format("%06d", key % 1_000_000),
                String.format("%012d", key), "400000" + String.format("%010d", key), "000000",
                new BigDecimal("100"), "643", "TERM0001", "POS", "MERCH0000000001", "5411", "ACQ001",
                "ISS001", BigDecimal.ONE, TransactionStatus.APPROVED, null, "ABC123", 1,
                Instant.parse("2026-01-15T10:00:00Z"), Instant.parse("2026-01-15T10:00:01Z"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class BrokerTestConfig {
        @Bean
        DirectExchange deadLetterExchange() {
            return new DirectExchange(RabbitMQConfig.DLX_EXCHANGE, true, false);
        }

        @Bean
        Queue deadLetterQueue() {
            return QueueBuilder.durable(RabbitMQConfig.DLQ_QUEUE).ttl(60_000).build();
        }

        @Bean
        Binding deadLetterBinding(DirectExchange deadLetterExchange, Queue deadLetterQueue) {
            return BindingBuilder.bind(deadLetterQueue).to(deadLetterExchange).with(RabbitMQConfig.DLQ_ROUTING_KEY);
        }

        @Bean
        SimpleMessageConverter testMessageConverter() {
            SimpleMessageConverter converter = new SimpleMessageConverter();
            converter.setAllowedListPatterns(List.of("com.processing.common.dto.transactionlogger.*",
                    "java.lang.*", "java.util.*", "java.math.*", "java.time.*"));
            return converter;
        }
    }
}
