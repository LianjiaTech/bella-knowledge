package com.ke.bella.files.configuration;

import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.serializer.JsonSerializer;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategy;
import com.ke.bella.files.protocol.OpenAIFile;
import com.ke.bella.files.service.broadcast.BroadcastService;
import com.ke.bella.openapi.BellaContext;

@ConditionalOnProperty(name = "kafka.enabled", havingValue = "true", matchIfMissing = false)
@Configuration
@EnableKafka
public class KafkaConfig {

    @Value("${spring.kafka.producer.bootstrap-servers}")
    private String bootstrapServers;

    @Value("${spring.kafka.producer.topic.broadcast}")
    private String topic;

    @Bean
    public ProducerFactory<String, Object> producerFactory() {
        Map<String, Object> configProps = new HashMap<>();
        configProps.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        configProps.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        configProps.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, JsonSerializer.class);

        ObjectMapper objectMapper = new ObjectMapper();
        objectMapper.setPropertyNamingStrategy(PropertyNamingStrategy.SNAKE_CASE);
        objectMapper.setSerializationInclusion(JsonInclude.Include.NON_NULL);
        JsonSerializer<Object> jsonSerializer = new JsonSerializer<>(objectMapper);
        configProps.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, jsonSerializer);
        return new DefaultKafkaProducerFactory<>(configProps, new StringSerializer(), jsonSerializer);
    }

    @Bean
    public KafkaTemplate<String, Object> kafkaTemplate(ProducerFactory<String, Object> producerFactory) {
        return new KafkaTemplate<>(producerFactory);
    }

    @Primary
    @Bean
    public BroadcastService kafkaBroadcastService(KafkaTemplate<String, Object> kafkaTemplate) {
        return (message, successCallback, failCallback) -> {
            Map<String, Object> snapshot = BellaContext.snapshot();
            String fileId = null;
            if (message != null && message.getData() instanceof OpenAIFile) {
                fileId = ((OpenAIFile) message.getData()).getId();
            }
            if (fileId == null || fileId.isEmpty()) {
                kafkaTemplate.send(topic, message).addCallback(
                        success -> {
                            BellaContext.replace(snapshot);
                            successCallback.run();
                        },
                        failure -> {
                            BellaContext.replace(snapshot);
                            failCallback.run();
                        });
            } else {
                kafkaTemplate.send(topic, fileId, message).addCallback(
                        success -> {
                            BellaContext.replace(snapshot);
                            successCallback.run();
                        },
                        failure -> {
                            BellaContext.replace(snapshot);
                            failCallback.run();
                        });
            }
        };
    }
}
