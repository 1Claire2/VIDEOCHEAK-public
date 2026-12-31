package com.videocheak.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import com.videocheak.media.VideoMapper;
import com.videocheak.media.VideoRow;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

/** Publishes duplicate deliveries only to an exclusive temporary RabbitMQ queue. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "spring.rabbitmq.listener.simple.auto-startup=false")
class BackendRabbitDuplicateIT {
    @Autowired VideoMapper videos;
    @Autowired ReviewTaskMapper tasks;
    @Autowired ReviewStageMapper stages;
    @Autowired ReviewConsumer consumer;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Value("${spring.rabbitmq.host}") String rabbitHost;
    @Value("${spring.rabbitmq.port}") int rabbitPort;
    @Value("${spring.rabbitmq.username}") String rabbitUser;
    @Value("${spring.rabbitmq.password}") String rabbitPassword;
    private Long videoId;
    private Long taskId;

    @Test
    void duplicateDeliveryIsAcknowledgedWithoutSecondClaim() throws Exception {
        VideoRow video = new VideoRow();
        video.ownerId = 1L;
        video.uploadId = UUID.randomUUID().toString();
        video.fileName = "backend-rabbit-fixture.mp4";
        video.objectKey = "backend-test/" + video.uploadId;
        video.sizeBytes = 1L;
        video.durationMs = 1000L;
        video.formatName = "mp4";
        video.videoCodec = "mpeg4";
        video.audioTracks = "[]";
        video.version = 0;
        video.status = "PENDING_REVIEW";
        video.createdAt = Instant.now();
        assertEquals(1, videos.insert(video));
        videoId = video.id;

        ReviewTaskRow task = new ReviewTaskRow();
        task.videoId = videoId;
        task.videoVersion = 0;
        task.reviewRound = 1;
        task.ruleVersion = "v1";
        task.status = "QUEUED";
        task.currentStage = "MEDIA_CHECK";
        task.attempts = 0;
        task.maxAttempts = 3;
        task.generation = 0;
        task.version = 0;
        task.createdAt = Instant.now();
        task.updatedAt = task.createdAt;
        assertEquals(1, tasks.insert(task));
        taskId = task.id;
        stages.add(taskId);

        com.rabbitmq.client.ConnectionFactory factory =
                new com.rabbitmq.client.ConnectionFactory();
        factory.setHost(rabbitHost);
        factory.setPort(rabbitPort);
        factory.setUsername(rabbitUser);
        factory.setPassword(rabbitPassword);
        try (com.rabbitmq.client.Connection connection = factory.newConnection();
             Channel channel = connection.createChannel()) {
            String queue = channel.queueDeclare("", false, true, true, null)
                    .getQueue();
            byte[] body = json.writeValueAsBytes(new ReviewMessage(
                    0L, "TASK_RUN", taskId, videoId, 0,
                    "MEDIA_CHECK", 0, 0));
            channel.basicPublish("", queue, null, body);
            channel.basicPublish("", queue, null, body);

            deliver(channel, queue);
            for (int attempt = 0; attempt < 50; attempt++) {
                if ("RETRY_WAIT".equals(tasks.byId(taskId).status)) break;
                Thread.sleep(100);
            }
            assertEquals("RETRY_WAIT", tasks.byId(taskId).status);
            assertEquals(1, tasks.byId(taskId).attempts);

            deliver(channel, queue);
            assertEquals(1, tasks.byId(taskId).attempts);
            assertEquals("RETRY_WAIT", tasks.byId(taskId).status);
            assertEquals(0, channel.messageCount(queue));
        }
    }

    private void deliver(Channel channel, String queue) throws Exception {
        GetResponse delivery = channel.basicGet(queue, false);
        assertNotNull(delivery);
        MessageProperties properties = new MessageProperties();
        properties.setDeliveryTag(delivery.getEnvelope().getDeliveryTag());
        consumer.receive(new Message(delivery.getBody(), properties), channel);
    }

    @AfterEach
    void removeOnlyThisFixture() {
        if (taskId != null) {
            jdbc.update("DELETE FROM review_task_actions WHERE task_id=?", taskId);
            jdbc.update("DELETE FROM review_task_stages WHERE task_id=?", taskId);
            jdbc.update("DELETE FROM review_tasks WHERE id=?", taskId);
        }
        if (videoId != null) {
            jdbc.update("DELETE FROM videos WHERE id=?", videoId);
        }
    }
}
