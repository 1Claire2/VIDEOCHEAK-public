package com.videocheak.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.videocheak.media.VideoMapper;
import com.videocheak.analysis.AnalysisService;
import com.videocheak.agent.AgentReviewService;
import com.videocheak.human.HumanReviewService;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import software.amazon.awssdk.core.exception.SdkException;

@Configuration
class ReviewRabbitConfig {
    static final String EXCHANGE = "videocheak.review";
    static final String TASK_QUEUE = "videocheak.review.tasks";
    static final String FAILED_QUEUE = "videocheak.review.failed";

    @Bean
    DirectExchange reviewExchange() {
        return new DirectExchange(EXCHANGE, true, false);
    }

    @Bean
    Queue reviewTaskQueue() {
        return QueueBuilder.durable(TASK_QUEUE).build();
    }

    @Bean
    Queue reviewFailedQueue() {
        return QueueBuilder.durable(FAILED_QUEUE).build();
    }

    @Bean
    Binding taskBinding() {
        return BindingBuilder.bind(reviewTaskQueue()).to(reviewExchange()).with("task");
    }

    @Bean
    Binding failedBinding() {
        return BindingBuilder.bind(reviewFailedQueue()).to(reviewExchange()).with("failed");
    }
}

record ReviewMessage(long eventId, String eventType, Long taskId, long videoId,
                     Integer videoVersion, String stage, Integer generation,
                     Integer expectedAttempts) { }

@Component
class ReviewOutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(ReviewOutboxPublisher.class);
    private final ReviewEventMapper events;
    private final ReviewTaskMapper tasks;
    private final VideoMapper videos;
    private final RabbitTemplate rabbit;
    private final ObjectMapper json;

    ReviewOutboxPublisher(ReviewEventMapper events, ReviewTaskMapper tasks,
                          VideoMapper videos, RabbitTemplate rabbit, ObjectMapper json) {
        this.events = events;
        this.tasks = tasks;
        this.videos = videos;
        this.rabbit = rabbit;
        this.json = json;
    }

    @Scheduled(fixedDelay = 5000)
    public void publishDue() {
        for (ReviewEventRow event : events.due()) {
            if (events.claim(event.id, Instant.now().plus(Duration.ofMinutes(1))) != 1) {
                continue;
            }
            try {
                ReviewTaskRow task = event.taskId == null ? null : tasks.byId(event.taskId);
                var video = videos.selectById(event.videoId);
                ReviewMessage body = new ReviewMessage(event.id, event.eventType, event.taskId,
                        event.videoId, video == null ? null : video.version,
                        task == null ? null : task.currentStage,
                        event.generation,
                        event.expectedAttempts);
                MessageProperties properties = new MessageProperties();
                properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
                properties.setDeliveryMode(org.springframework.amqp.core.MessageDeliveryMode.PERSISTENT);
                properties.setMessageId(event.eventKey);
                Message message = new Message(json.writeValueAsBytes(body), properties);
                CorrelationData correlation = new CorrelationData(event.eventKey);
                String route = "TASK_FAILED".equals(event.eventType) ? "failed" : "task";
                rabbit.send(ReviewRabbitConfig.EXCHANGE, route, message, correlation);
                var confirm = correlation.getFuture().get(10, TimeUnit.SECONDS);
                if (!confirm.isAck() || correlation.getReturned() != null) {
                    throw new IllegalStateException("RabbitMQ did not accept or route event");
                }
                events.sent(event.id);
            } catch (Exception error) {
                log.warn("Review event publication deferred event={}", event.id, error);
                events.defer(event.id, Instant.now().plusSeconds(30));
            }
        }
    }
}

@Component
class ReviewConsumer {
    private static final Logger log = LoggerFactory.getLogger(ReviewConsumer.class);
    private final ReviewTaskService tasks;
    private final AnalysisService analysis;
    private final AgentReviewService agent;
    private final HumanReviewService human;
    private final ObjectMapper json;
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService workers;
    private final Semaphore permits;

    ReviewConsumer(ReviewTaskService tasks, AnalysisService analysis,
                   AgentReviewService agent, HumanReviewService human,
                   ObjectMapper json,
                   @org.springframework.beans.factory.annotation.Value("${app.review.global-concurrency:4}")
                   int concurrency) {
        this.tasks = tasks;
        this.analysis = analysis;
        this.agent = agent;
        this.human = human;
        this.json = json;
        this.workers = Executors.newFixedThreadPool(concurrency);
        this.permits = new Semaphore(concurrency);
    }

    @RabbitListener(queues = ReviewRabbitConfig.TASK_QUEUE)
    public void receive(Message message, Channel channel) throws IOException {
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        ReviewMessage event;
        try {
            event = json.readValue(message.getBody(), ReviewMessage.class);
        } catch (Exception invalid) {
            channel.basicReject(deliveryTag, false);
            return;
        }

        try {
            if ("VIDEO_READY".equals(event.eventType())) {
                tasks.onVideoReady(event.videoId());
            } else if ("REVIEW_FINALIZED".equals(event.eventType())) {
                human.recordNotification(event.videoId());
            } else if ("TASK_RUN".equals(event.eventType())
                    && event.taskId() != null && event.generation() != null
                    && event.expectedAttempts() != null) {
                permits.acquire();
                String token;
                try {
                    token = tasks.claim(event.taskId(), event.generation(),
                            event.expectedAttempts());
                    if (token == null) {
                        permits.release();
                    } else {
                        workers.execute(() -> {
                            try {
                                runTask(event, token);
                            } finally {
                                permits.release();
                            }
                        });
                    }
                } catch (Exception error) {
                    permits.release();
                    throw error;
                }
            }
            channel.basicAck(deliveryTag, false);
        } catch (Exception error) {
            log.warn("Review message will be redelivered event={}", event.eventId(), error);
            channel.basicNack(deliveryTag, false, true);
        }
    }

    private void runTask(ReviewMessage event, String token) {
        var heartbeat = heartbeats.scheduleAtFixedRate(
                () -> tasks.renew(event.taskId(), token), 60, 60, TimeUnit.SECONDS);
        try {
            ReviewTaskRow task = tasks.task(event.taskId());
            if ("MEDIA_CHECK".equals(task.currentStage)) {
                tasks.checkMedia(event.taskId(), token);
            } else if ("AD_EVIDENCE".equals(task.currentStage)) {
                analysis.run(event.taskId(), token);
            } else if ("AGENT_REVIEW".equals(task.currentStage)) {
                agent.run(event.taskId(), token);
            } else {
                throw new IllegalStateException("Unknown review stage");
            }
            tasks.succeed(event.taskId(), token);
        } catch (ReviewTaskService.StaleVideoException stale) {
            tasks.cancel(event.taskId());
        } catch (AnalysisService.StaleAnalysisException stale) {
            tasks.cancel(event.taskId());
        } catch (AgentReviewService.StaleAgentException stale) {
            // An expired worker must not cancel a newer generation.
        } catch (Exception error) {
            String code = error instanceof AnalysisService.AnalysisFailureException known
                    ? known.code
                    : error instanceof AgentReviewService.AgentFailureException known
                    ? known.code
                    : error instanceof com.videocheak.media.MediaProbe.InvalidMediaException
                    ? "MEDIA_INVALID"
                    : error instanceof SdkException ? "OBJECT_STORAGE_UNAVAILABLE"
                    : error instanceof IOException ? "MEDIA_PROCESSOR_UNAVAILABLE"
                    : "DEPENDENCY_UNAVAILABLE";
            tasks.fail(event.taskId(), token, code);
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        } finally {
            heartbeat.cancel(false);
        }
    }

    @jakarta.annotation.PreDestroy
    public void close() {
        heartbeats.shutdownNow();
        workers.shutdownNow();
    }
}
