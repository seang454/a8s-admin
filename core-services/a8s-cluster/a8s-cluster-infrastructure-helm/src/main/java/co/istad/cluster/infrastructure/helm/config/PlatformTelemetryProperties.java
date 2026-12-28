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
    private String centralS3Bucket = "thanos-metrics";
    private String centralLokiEndpoint = "https://otlp.seang.shop/loki/api/v1/push";
    private String centralOtlpEndpoint = "https://otlp.seang.shop";
    private String centralPromRemoteWriteUrl = "https://otlp.seang.shop/api/v1/write";
    private String centralPyroscopeEndpoint = "https://otlp.seang.shop";
    private String centralThanosEndpoint = "https://thanos-querier.seang.shop";
    private boolean enableRemoteWrite = false;
    private boolean enablePromRemoteWrite = false;
    private boolean enableContinuousProfiling = true;
    private String cfAccessClientId = "";
    private String cfAccessClientSecret = "";
    private String otlpAuthUser = "";
    private String otlpAuthPassword = "";
    private String s3AccessKey = "";
    private String s3SecretKey = "";
    private String kafkaSaslMechanism = "SCRAM-SHA-512";
    private String observabilityMode = "dev";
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
