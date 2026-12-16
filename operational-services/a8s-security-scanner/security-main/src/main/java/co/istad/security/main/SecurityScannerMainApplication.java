package co.istad.security.main;

import com.mongodb.client.MongoClient;
import org.bson.UuidRepresentation;
import org.axonframework.eventhandling.tokenstore.TokenStore;
import org.axonframework.eventsourcing.eventstore.EventStorageEngine;
import org.axonframework.extensions.mongo.DefaultMongoTemplate;
import org.axonframework.extensions.mongo.MongoTemplate;
import org.axonframework.extensions.mongo.eventsourcing.eventstore.MongoEventStorageEngine;
import org.axonframework.extensions.mongo.eventsourcing.tokenstore.MongoTokenStore;
import org.axonframework.serialization.Serializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.mongodb.autoconfigure.MongoClientSettingsBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.data.mongodb.repository.config.EnableMongoRepositories;

@SpringBootApplication(scanBasePackages = {
    "co.istad.security",
    "co.istad.a8scommonsecurity",
    "co.istad.a8scommoncore"
})
@EnableMongoRepositories(basePackages = "co.istad.security.dataaccess.repository")
public class SecurityScannerMainApplication {

    public static void main(String[] args) {
        SpringApplication.run(SecurityScannerMainApplication.class, args);
    }

    @Bean
    public MongoClientSettingsBuilderCustomizer standardUuidRepresentationCustomizer() {
        return builder -> builder.uuidRepresentation(UuidRepresentation.STANDARD);
    }

    @Bean
    public MongoTemplate axonMongoTemplate(
            MongoClient mongoClient,
            @Value("${a8s.axon.mongo-database:a8s_security_db}") String databaseName) {
        return DefaultMongoTemplate.builder()
                .mongoDatabase(mongoClient, databaseName)
                .build();
    }

    @Bean
    public EventStorageEngine eventStorageEngine(MongoTemplate axonMongoTemplate, Serializer serializer) {
        return MongoEventStorageEngine.builder()
                .mongoTemplate(axonMongoTemplate)
                .eventSerializer(serializer)
                .snapshotSerializer(serializer)
                .build();
    }

    @Bean
    public TokenStore tokenStore(MongoTemplate axonMongoTemplate, Serializer serializer) {
        return MongoTokenStore.builder()
                .mongoTemplate(axonMongoTemplate)
                .serializer(serializer)
                .build();
    }
}
