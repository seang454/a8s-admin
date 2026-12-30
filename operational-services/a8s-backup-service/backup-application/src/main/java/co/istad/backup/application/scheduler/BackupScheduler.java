package co.istad.backup.application.scheduler;

import co.istad.backup.service.BackupService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration
@EnableScheduling
@RequiredArgsConstructor
public class BackupScheduler {

    private final BackupService backups;

    @Scheduled(fixedDelay = 5_000, initialDelay = 10_000)
    void watchJobs() {
        backups.watchJobs();
    }

    @Scheduled(fixedDelay = 20_000, initialDelay = 15_000)
    void runDuePlans() {
        backups.runDuePlans();
    }
}
