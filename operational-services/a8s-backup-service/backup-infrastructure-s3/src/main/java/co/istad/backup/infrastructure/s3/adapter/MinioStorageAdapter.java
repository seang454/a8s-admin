package co.istad.backup.infrastructure.s3.adapter;

import co.istad.backup.service.BackupException;
import co.istad.backup.service.port.StoragePort;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.http.Method;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class MinioStorageAdapter implements StoragePort {

    /** A little more than a job may take. */
    private static final int LINK_HOURS = 4;

    private final MinioClient minio;
    private final String bucket;
    private volatile boolean bucketExists;

    @FunctionalInterface
    private interface Request<T> {
        T send() throws Exception;
    }

    public MinioStorageAdapter(
            @Value("${minio.endpoint:http://localhost:9000}") String endpoint,
            @Value("${minio.access-key:}") String accessKey,
            @Value("${minio.secret-key:}") String secretKey,
            @Value("${minio.bucket-name:a8s-database-backups}") String bucket
    ) {
        this.minio = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey).build();
        this.bucket = bucket;
    }

    @Override
    public String uploadLink(String file) {
        return send(() -> {
            if (!bucketExists) {
                if (!minio.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                    minio.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                }
                bucketExists = true;
            }
            return link(Method.PUT, file);
        });
    }

    @Override
    public String downloadLink(String file) {
        return send(() -> link(Method.GET, file));
    }

    private String link(Method method, String file) throws Exception {
        return minio.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                .method(method).bucket(bucket).object(file).expiry(LINK_HOURS, TimeUnit.HOURS).build());
    }

    @Override
    public Optional<Long> size(String file) {
        return send(() -> {
            try {
                return Optional.of(minio.statObject(StatObjectArgs.builder().bucket(bucket).object(file).build()).size());
            } catch (ErrorResponseException ex) {
                if ("NoSuchKey".equals(ex.errorResponse().code())) {
                    return Optional.empty();
                }
                throw ex;
            }
        });
    }

    @Override
    public InputStream open(String file) {
        return send(() -> minio.getObject(GetObjectArgs.builder().bucket(bucket).object(file).build()));
    }

    @Override
    public void delete(String file) {
        send(() -> {
            minio.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(file).build());
            return null;
        });
    }

    private static <T> T send(Request<T> request) {
        try {
            return request.send();
        } catch (Exception ex) {
            log.error("The backup storage did not answer as expected: {}", ex.getMessage());
            throw new BackupException(BackupException.Reason.UNAVAILABLE, "The backup storage cannot be reached right now. Please try again.");
        }
    }
}
