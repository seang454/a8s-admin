# SonarQube & DefectDojo Isolated Integration Flow (OIDC SSO + Private Workspace Access)

## Overview
This guide documents the **Defense-in-Depth (2-layer isolation)** architecture for integrating **SonarQube**, **Trivy**, and **DefectDojo** with the A8S platform so that:
- Every user's deployment scan data is **strictly private** to their workspace (`ws-<workspaceId>`).
- Backend API tokens never reach the browser.
- Users can both view **Security & Quality** summaries directly inside the A8S dashboard (Layer 1) and click through to the native SonarQube / DefectDojo UIs via **Keycloak / IAM OIDC SSO** (`https://auth.seang.shop`) without re-entering passwords or seeing other users' projects (Layer 2).

---

## End-to-End Architecture Flow

```mermaid
flowchart TD
    U["User logs in once via auth.seang.shop"] --> A8S["A8S Dashboard"]
    J["Jenkins Build (Sonar + Trivy + DefectDojo)"] -->|"1. Create Private project/product<br/>locked to group ws-<workspaceId>"| SD["SonarQube & DefectDojo"]
    J -->|"2. Save projectKey & productId"| SEC["SecurityScannerMainApplication"]

    A8S -->|"3. Open Security & Quality tab"| SEC
    SEC -->|"4. Check WorkspaceOwnershipGuard"| CHECK{"Owns project?"}
    CHECK -->|"No"| DENY["403 Forbidden"]
    CHECK -->|"Yes"| SUMMARY["5. Fetch summary via backend API tokens<br/>& render inside A8S"]

    SUMMARY -->|"6. Click 'Open in SonarQube / DefectDojo'"| SSO["7. OIDC SSO via auth.seang.shop<br/>(no password re-entry)"]
    SSO --> SD_UI["8. Native UI shows ONLY ws-<workspaceId> private projects"]
```

---

## Why Combining Both Layers Is Secure

1. **No public projects:** Every SonarQube project (`visibility=private`) and DefectDojo product is locked to `ws-<workspaceId>` from creation — even if a user guesses another project's URL or ID, SonarQube/DefectDojo returns `403` / `404`.
2. **No shared tokens in browser:** The A8S **Security & Quality** tab fetches summaries server-side in `SecurityScannerMainApplication` (`a8s-security-scanner`, port `20274`) only after `workspaceOwnershipGuard.canAccessProject(projectId, authentication)` passes.
3. **Seamless single login (no second password):** OIDC SSO uses your existing `https://auth.seang.shop` session, so SonarQube and DefectDojo never store or see user passwords.

---

## Step-by-Step Setup

### 1. Register 2 OIDC Clients in `https://auth.seang.shop`
- **Client 1 (`sonarqube`):**
  - Redirect URI: `https://<your-sonarqube-domain>/oauth2/callback/oidc`
  - Scopes: `openid profile email groups`
- **Client 2 (`defectdojo`):**
  - Redirect URI: `https://<your-defectdojo-domain>/complete/oidc/`
  - Scopes: `openid profile email groups`
- Include a **`groups`** claim in the token / userinfo listing the user's workspace groups (e.g. `ws-<workspaceId>`).

### 2. Configure SonarQube (Private + OIDC)
- **Make all new projects private by default:**
  `Administration → Projects → Management → Default visibility = Private`
- **Enable OIDC SSO:**
  Configure `sonar.auth.oidc.*` (or the Keycloak OIDC plugin) with:
  - `issuerUri`: `https://auth.seang.shop`
  - Client ID & Client Secret for `sonarqube`
  - **Synchronize groups**: enabled (mapped to the `groups` claim)

### 3. Configure DefectDojo (Private + OIDC)
- Set DefectDojo OIDC environment variables:
  ```env
  DD_SOCIAL_AUTH_OIDC_OIDC_ENDPOINT=https://auth.seang.shop
  DD_SOCIAL_AUTH_OIDC_KEY=defectdojo
  DD_SOCIAL_AUTH_OIDC_SECRET=<client_secret>
  DD_SOCIAL_AUTH_AZUREAD_TENANT_OAUTH2_ENABLED=false
  ```
- Ensure new OIDC users get **no global product access** — only permissions granted to their `ws-<workspaceId>` group.

### 4. Wire Jenkins + `SecurityScannerMainApplication`
- **In Jenkins (`sharelib/vars/a8sSonarScan.groovy` & `uploadDefectDojo.groovy`):**
  - Create the SonarQube project via `/api/projects/create` with `visibility=private` and bind group `ws-<workspaceId>` via `/api/permissions/add_group`.
  - Create/update the DefectDojo Product (`ws-<workspaceId>-<projectId>`) and attach group `ws-<workspaceId>`.
- **In `SecurityScannerMainApplication` (`:20274`):**
  - Configure `SONARQUBE_URL`, `SONARQUBE_TOKEN`, `DEFECTDOJO_URL`, and `DEFECTDOJO_TOKEN` in environment variables (never commit real tokens to Git).
  - Guard all project report endpoints with `workspaceOwnershipGuard.canAccessProject(projectId, authentication)`:
    - **SonarQube API:** `/api/qualitygates/project_status`, `/api/measures/component` (bugs, vulnerabilities, smells, coverage), `/api/issues/search`
    - **DefectDojo API:** `/api/v2/findings/?product=<dojoProductId>` (Trivy CVEs by severity)
  - Return the summary metrics plus the private `sonarUrl` / `defectDojoUrl` deep links to the A8S **Security & Quality** tab.
