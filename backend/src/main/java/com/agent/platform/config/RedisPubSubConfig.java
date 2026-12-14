package com.agent.platform.config;

import com.agent.platform.service.HitlApprovalService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;

/**
 * Subscribes each backend instance to the Redis Pub/Sub channel for distributed HITL wakeup.
 */
@Configuration
public class RedisPubSubConfig {

    @Bean
    public RedisMessageListenerContainer hitlRedisListenerContainer(RedisConnectionFactory connectionFactory,
                                                                    HitlApprovalService hitlApprovalService) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(
                (message, pattern) -> hitlApprovalService.onPubSubMessage(new String(message.getBody(), StandardCharsets.UTF_8)),
                new ChannelTopic(HitlApprovalService.PUBSUB_CHANNEL)
        );
        return container;
    }
}
