package com.demo.cache.config;

import com.demo.cache.service.CacheInvalidationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;

/**
 * Wires up Redis pub/sub so that a cache invalidation event published
 * from any service instance propagates to ALL running instances.
 *
 * Flow:
 *   1. Product is updated → ProductService publishes to "product:invalidate"
 *   2. Redis fans the message out to every subscriber
 *   3. Each instance's CacheInvalidationListener evicts the key from its
 *      local Caffeine cache immediately
 *
 * This ensures cross-instance Caffeine consistency without polling.
 */
@Configuration
public class RedisSubscriberConfig {

    public static final String INVALIDATION_CHANNEL = "product:invalidate";

    @Bean
    public ChannelTopic invalidationTopic() {
        return new ChannelTopic(INVALIDATION_CHANNEL);
    }

    @Bean
    public MessageListenerAdapter invalidationListenerAdapter(CacheInvalidationListener listener) {
        return new MessageListenerAdapter(listener, "onInvalidate");
    }

    @Bean
    public RedisMessageListenerContainer redisListenerContainer(
            RedisConnectionFactory connectionFactory,
            MessageListenerAdapter invalidationListenerAdapter,
            ChannelTopic invalidationTopic) {

        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(invalidationListenerAdapter, invalidationTopic);
        return container;
    }
}
