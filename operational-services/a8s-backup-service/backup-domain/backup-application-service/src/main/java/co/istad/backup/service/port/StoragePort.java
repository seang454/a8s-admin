package co.istad.backup.service.port;

import java.io.InputStream;
import java.util.Optional;

/** Where the files of the backups are. */
public interface StoragePort {

    /** Lets whoever has it save this one file, for some hours. */
    String uploadLink(String file);

    String downloadLink(String file);

    /** Empty when there is no such file. */
    Optional<Long> size(String file);

    InputStream open(String file);

    void delete(String file);
}
