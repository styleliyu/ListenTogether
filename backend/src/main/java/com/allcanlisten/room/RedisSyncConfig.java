package com.allcanlisten.room;

import java.nio.charset.StandardCharsets;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "true")
class RedisSyncConfig {
    @Bean
    RedisMessageListenerContainer roomEventListenerContainer(
            RedisConnectionFactory connectionFactory, RoomChannel channel) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        MessageListener listener = (message, pattern) -> {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            int sep = body.lastIndexOf(':');
            if (sep <= 0 || sep >= body.length() - 1) return;
            String roomId = body.substring(0, sep);
            try {
                long seq = Long.parseLong(body.substring(sep + 1));
                channel.onRemoteHint(roomId, seq);
            } catch (NumberFormatException ignored) {
                // Ignore malformed hint frames.
            }
        };
        container.addMessageListener(listener, new ChannelTopic(RoomEventPublisher.CHANNEL));
        return container;
    }
}
