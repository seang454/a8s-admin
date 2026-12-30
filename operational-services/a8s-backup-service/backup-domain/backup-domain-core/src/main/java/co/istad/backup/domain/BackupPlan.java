package co.istad.backup.domain;

import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

@Getter
@Setter
public class BackupPlan {

    private DatabaseTarget target;
    private boolean enabled;
    /** Five fields, as in crontab; null for backups by hand only. */
    private String schedule;
    private Instant startAt;
    /** How many scheduled backups stay. Those made by hand stay until somebody deletes them. */
    private int keep = 5;
    private Instant nextAt;
    /** Failures from before do not count any more. */
    private Instant savedAt;
}
