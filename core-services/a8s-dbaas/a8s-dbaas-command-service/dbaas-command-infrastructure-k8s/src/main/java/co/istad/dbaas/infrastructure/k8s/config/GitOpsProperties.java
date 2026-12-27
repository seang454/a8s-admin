package co.istad.dbaas.infrastructure.k8s.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "a8s.gitops")
public class GitOpsProperties {
    private String repoUrl = "https://github.com/seang454/db-cluster-gitops.git";
    private String singleDbRepoUrl = "https://github.com/seang454/gitops-db-single.git";
    private String blueprintsRepoUrl = "https://github.com/seang454/a8s-blueprints.git";
    private String defaultRevision = "master";
    private String githubToken;
    private String githubApiUrl = "https://api.github.com";
    private String haDbChartPath = "databases/ha-cluster-database/db-cluster";
    private String singleDbChartRoot = "databases/single-database";
    private String valuesPathTemplate = "db-cluster/clusters/{clusterAgentName}/{namespace}/{releaseName}/values.yaml";
}
