package co.istad.cluster.infrastructure.helm.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "platform.telemetry")
public class PlatformTelemetryProperties {
    private boolean enabled = true;
    private String centralKafkaEndpoint = "kafka.seang.shop:9092";
    private String centralS3Endpoint = "https://s3.seang.shop";
    private String centralS3Bucket = "a8s-telemetry-metrics";
    private String centralLokiEndpoint = "https://loki.seang.shop/loki/api/v1/push";
    private String centralThanosEndpoint = "https://thanos-querier.seang.shop";
    private String s3AccessKey = "a8s-minio-admin";
    private String s3SecretKey = "a8s-minio-secret-change-me";
    private String kafkaSaslMechanism = "SCRAM-SHA-512";
    private String centralPromRemoteWriteUrl = "https://otlp.seang.shop/api/v1/write";
    private boolean enablePromRemoteWrite = false;
    private String otlpAuthUser = "";
    private String otlpAuthPassword = "";
    private String spokeMetricsMode = "thanos_sidecar";
    /** Where to ask whether a cluster's metrics arrive; centralThanosEndpoint answers for Thanos Sidecar. */
    private String centralPrometheusUrl = "https://prometheus.seang.shop";
    private String centralQueryUser = "";
    /** Login file for the central cluster; empty means its list of clusters is edited by hand. */
    private String centralMonitoringKubeconfigPath = "";
    private String centralEgressIp = "";
    /** Turn off where A8S and central monitoring share one public IP: A8S is let in there, and that is fine. */
    private boolean checkOpenGrpcPort = true;
    private String centralQueryPassword = "";
    private int thanosGrpcPort = 10901;
}
