package co.istad.security.service.port.output;

import java.util.Map;

/**
 * Hexagonal Output Port for verifying container image cryptographic signatures
 * (Cosign accessories stored in Harbor).
 */
public interface ImageSignaturePort {

    Map<String, Object> getWorkspaceSignedImages(String workspaceNamespace, String projectName);
}
