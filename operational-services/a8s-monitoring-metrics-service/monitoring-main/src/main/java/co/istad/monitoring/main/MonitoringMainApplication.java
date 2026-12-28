package co.istad.monitoring.main;

import org.axonframework.eventsourcing.eventstore.EventStorageEngine;
import org.axonframework.eventsourcing.eventstore.inmemory.InMemoryEventStorageEngine;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.repository.configuration.EnableRedisRepositories;

@SpringBootApplication(scanBasePackages = {
    "co.istad.monitoring",
    "co.istad.a8scommonsecurity",
    "co.istad.a8scommoncore"
})
@EnableRedisRepositories(basePackages = "co.istad.monitoring.dataaccess.repository")
public class MonitoringMainApplication {

    public static void main(String[] args) {
        SpringApplication.run(MonitoringMainApplication.class, args);
    }

    @Bean
    public EventStorageEngine eventStorageEngine() {
        return new InMemoryEventStorageEngine();
    }
}
