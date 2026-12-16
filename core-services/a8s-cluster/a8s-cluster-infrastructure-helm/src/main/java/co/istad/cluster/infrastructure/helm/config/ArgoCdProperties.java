package co.istad.cluster.infrastructure.helm.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "argocd")
public class ArgoCdProperties {
    private boolean enabled = true;
    private boolean bootstrapEnabled = true;
    private String version = "v2.12.6";
    private String manifestUrlTemplate = "https://raw.githubusercontent.com/argoproj/argo-cd/%s/manifests/install.yaml";
    private String serverUrl = "https://argocd-production.seang.shop";
    private String token;
    private String username;
    private String password;
    private boolean bypassSslVerification = true;

    // Stage 2: Hub-and-Spoke argocd-agent configuration
    private String hubKubeconfigPath = "";
    private String agentPrincipalAddr = "103.78.129.183:30843";
    private String agentImage = "ghcr.io/argoproj-labs/argocd-agent/argocd-agent:latest";
    private String agentMode = "managed";
    private String agentAuthMethod = "mtls";
    private String agentAuthCredentials = "";
    private boolean agentInsecureTls = true;

    // Centralized GitOps private repo credentials (auto-synced to Hub argocd namespace on startup, then mirrored to spokes)
    private String gitopsRepoUrl = "https://github.com/seang454";
    private String gitopsRepoUsername = "seang454";
    private String gitopsRepoToken = "";
    private String gitopsRepoSecretName = "github-seang454-repo-creds";
}
