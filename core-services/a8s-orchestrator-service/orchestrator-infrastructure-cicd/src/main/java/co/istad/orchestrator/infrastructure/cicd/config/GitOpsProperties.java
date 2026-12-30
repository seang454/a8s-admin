package co.istad.orchestrator.infrastructure.cicd.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "a8s.gitops")
public class GitOpsProperties {
    private String monolithRepoUrl = "https://github.com/seang454/gitops-monolithic.git";
    private String monolithRevision = "master";
    private String githubToken = "";
    private String githubApiUrl = "https://api.github.com";
}
