package com.demo.cache.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.msgpack.MessagePackFactory;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

/**
 * L2 — Redis configuration.
 *
 * On GCP, this would point at a Memorystore for Redis instance.
 * Set REDIS_HOST and REDIS_PORT via environment variables or GCP Secret Manager.
 *
 * Serialisation: we use MessagePack (binary JSON superset) instead of plain JSON.
 * This gives us ~30–40% smaller payloads and faster deserialisation compared to
 * JSON, at the cost of human-readability in redis-cli (use --no-auth-warning -c
 * for cluster or just inspect via your app logs in dev).
 *
 * If you prefer human-readable values in dev, swap MessagePackFactory for the
 * default ObjectMapper — it's a one-line change in objectMapper() below.
 */
@Configuration
public class RedisConfig {

    @Value("${spring.data.redis.host:localhost}")
    private String redisHost;

    @Value("${spring.data.redis.port:6379}")
    private int redisPort;

    // -----------------------------------------------------------------------
    // Connection
    // -----------------------------------------------------------------------

    @Bean
    public RedisConnectionFactory redisConnectionFactory() {
        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(redisHost, redisPort);
        return new LettuceConnectionFactory(config);
    }

    // -----------------------------------------------------------------------
    // Serialisation — MessagePack for compact binary storage
    // -----------------------------------------------------------------------

    @Bean
    public ObjectMapper msgpackObjectMapper() {
        return new ObjectMapper(new MessagePackFactory())
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory connectionFactory,
                                                        ObjectMapper msgpackObjectMapper) {
        var serializer = new Jackson2JsonRedisSerializer<>(msgpackObjectMapper, Object.class);

        var template = new RedisTemplate<String, Object>();
        template.setConnectionFactory(connectionFactory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(serializer);
        template.setHashKeySerializer(new StringRedisSerializer());
        template.setHashValueSerializer(serializer);
        template.afterPropertiesSet();
        return template;
    }
}
