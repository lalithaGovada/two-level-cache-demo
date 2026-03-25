package com.demo.cache.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;

/**
 * Redis pub/sub listener for cross-instance Caffeine invalidation.
 *
 * When any instance calls ProductCacheService.invalidate(), it publishes
 * the product ID to the "product:invalidate" channel. This listener
 * receives that event on every pod and evicts the key from the local
 * Caffeine heap — ensuring consistency across a horizontally scaled
 * GKE deployment without any polling or scheduled jobs.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CacheInvalidationListener implements MessageListener {

    private final ProductCacheService productCacheService;

    /**
     * Invoked by the Spring Redis listener container whenever a message
     * arrives on the invalidation channel.
     *
     * @param message raw Redis message — body is the UTF-8 product ID
     * @param pattern the channel pattern that matched (unused here)
     */
    @Override
    public void onMessage(Message message, byte[] pattern) {
        String productId = new String(message.getBody());
        log.debug("Received remote invalidation for id={}", productId);
        productCacheService.evictLocalCaffeine(productId);
    }

    /**
     * Alias used by the MessageListenerAdapter bean in RedisSubscriberConfig.
     * Spring calls this reflectively via the adapter.
     */
    public void onInvalidate(String productId) {
        log.debug("Adapter-routed invalidation for id={}", productId);
        productCacheService.evictLocalCaffeine(productId);
    }
}
