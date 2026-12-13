# Trivy & DefectDojo — Security Scanning, Hierarchy & CI/CD Integration Guide

## End-to-End A8S DevSecOps Pipeline Flow

```text
1. SonarQube  → Scans source code (bugs, code smells, coverage, quality gate)
2. Docker     → Builds your microservice container image
3. Trivy      → Scans the Docker image for OS + library CVEs, misconfigs & secrets
4. DefectDojo → Receives Trivy's JSON report, deduplicates CVEs, tracks SLAs & triage
5. Harbor/K8s → Pushes the verified image and deploys it to your cluster
```

In short: **Trivy** is the scanner that discovers vulnerabilities inside your built images/code, and **DefectDojo** is the management hub that stores, deduplicates, grades, and tracks those findings over time.

---

## Part 1: Trivy — All-in-One Security Scanner

**Trivy** (by Aqua Security) is a fast, open-source security scanner used in CI/CD pipelines to detect vulnerabilities, misconfigurations, secrets, and license risks.

### 1. Targets Trivy Can Scan
- **Container Images (`trivy image`)** — Local Docker images, remote registries (Harbor, Docker Hub, ECR, GCR), or `.tar` archives.
- **Filesystem / Source Repos (`trivy fs` / `trivy repo`)** — Local directories or remote Git repositories before building an image.
- **Kubernetes Clusters (`trivy k8s`)** — Live clusters, namespaces, pods, deployments, RBAC, and cluster compliance benchmarks (NSA, CIS, PSS).
- **Infrastructure as Code (`trivy config`)** — `Dockerfile`, Kubernetes YAML, Helm charts, Terraform, CloudFormation, and Docker Compose.
- **Virtual Machine Images (`trivy vm`)** — AWS AMIs, EBS snapshots, and disk images.
- **SBOM Files (`trivy sbom`)** — Re-scans existing CycloneDX or SPDX SBOM files for newly disclosed CVEs.

### 2. Security Checks (Scanners) It Runs
- **Vulnerabilities (`vuln`)** — Detects OS package CVEs (Alpine, Debian, Ubuntu, RHEL) and application dependency CVEs (Java/Maven/Gradle, Node.js, Python, Go, Rust, .NET, PHP, Ruby) with CVSS scores and **fixed versions**.
- **Misconfigurations (`misconfig`)** — Audits `Dockerfile`, K8s, Helm, and Terraform against security best practices (e.g., running as `root`, privileged containers, exposed ports).
- **Secret Detection (`secret`)** — Flags leaked AWS keys, GitHub tokens, private keys, JWTs, database passwords, and API keys.
- **Software Licenses (`license`)** — Audits open-source licenses (`MIT`, `Apache-2.0`, `GPL`, `AGPL`) to identify restricted or copyleft license risks.

### 3. CI/CD & Automation Capabilities
- **Security Gate (`--exit-code 1`)** — Fails a Jenkins build automatically if `CRITICAL` (or `HIGH`) vulnerabilities are detected (used in A8S `Jenkinsfile`).
- **Ignore Unfixed CVEs (`--ignore-unfixed`)** — Optional flag so builds only block on CVEs that actually have an available fix.
- **Ignore Policy (`.trivyignore`)** — Skip accepted or false-positive CVEs with optional expiration dates.
- **Multiple Output Formats** — `table`, `json` (uploaded to DefectDojo), `sarif` (GitHub Security), `cyclonedx` / `spdx` (SBOM), `junit`, and custom Go templates.
- **Local DB Caching & Air-Gapped Mode** — Downloads the Vulnerability DB and Java DB once (`--download-db-only` / `--download-java-db-only`), caches them locally, and supports offline scanning (`--skip-db-update`).
- **Trivy Operator (Kubernetes)** — Optional Kubernetes controller that continuously scans running pods in-cluster and exposes results as K8s CRDs + Prometheus metrics.

---

## Part 2: DefectDojo — 5-Level Hierarchy & Management Hub

Think of DefectDojo's **5-level hierarchy** like a folder tree that organizes every security scan from your highest-level category down to each individual CVE.

## Architecture Mapping (`microservice-v2` Example)

```text
Product Type: Workspace Projects
 └── Product: Workspace - ws-seang-da9e24
      ├── Engagement: Jenkins-14-config-service
      │    └── Test: Trivy Image Scan - config-service - 14-1467618b4d96
      │         ├── Finding #1: CVE-2025-xxxx (CRITICAL) — openssl 3.1.0 → fix: 3.1.4
      │         └── Finding #2: CVE-2025-yyyy (HIGH)     — tomcat-embed-core 11.0.x
      ├── Engagement: Jenkins-14-discovery-service
      │    └── Test: Trivy Image Scan - discovery-service - 14-1467618b4d96
      └── Engagement: Jenkins-14-organization-service
           └── Test: Trivy Image Scan - organization-service - 14-1467618b4d96
```

---

## The 5-Level Hierarchy

### 1. Product Type (Top-Level Group / Portfolio)
- **What it is:** A bucket that groups similar products together (like a department or workload category).
- **In Jenkinsfile:** Sent as `product_type_name=Workspace Projects` (for user workspaces) or `Web Applications`.
- **What you do here:** High-level reporting and role-based access control across a whole group of products.

### 2. Product (The Workspace / Application)
- **What it is:** The actual software system or tenant workspace being monitored over time.
- **In Jenkinsfile:** Sent as `product_name` (e.g., `Workspace - ws-seang-da9e24`).
- **Why it matters for A8S:** This is your **multi-tenant isolation boundary** — each user's workspace maps to its own Product, so User A only ever sees Findings belonging to User A's Product.
- **What lives here:** Overall Product Grade (`A`–`F`), SLA policy, total open CVEs, and historical trend charts.

### 3. Engagement (A Build, Release, or Service Pipeline)
- **What it is:** A container for a specific testing cycle — such as a CI/CD build, a release version, or a single microservice's continuous scan stream.
- **In Jenkinsfile:** Sent as `engagement_name=Jenkins-${BUILD_NUMBER}-${SERVICE_NAME}` (e.g., `Jenkins-14-config-service`).
- **Tip:** If you name it per-service (e.g., `microservice-v2-config-service`) instead of including `${BUILD_NUMBER}`, DefectDojo's `reimport-scan` keeps all builds of `config-service` under **one** Engagement and automatically tracks which CVEs were **newly introduced** vs. **fixed** between deploys.

### 4. Test (One Specific Scan Run)
- **What it is:** A single execution of a specific scanner inside an Engagement.
- **In Jenkinsfile:** Sent as:
  - `scan_type=Trivy Scan`
  - `test_title=Trivy Image Scan - ${SERVICE_NAME} - ${IMAGE_TAG}`
- **Why it exists:** One Engagement can have multiple different Tests (e.g., a Trivy Container Scan, a Dependency Scan, and a DAST Web Scan) all grouped under the same service/release.

### 5. Findings (The Individual Vulnerabilities)
- **What it is:** Each individual security issue discovered by the scanner inside that Test.
- **What each Finding contains:**
  - **Identity:** Title, CVE ID (e.g., `CVE-2025-12345`), CWE ID.
  - **Severity & Score:** `Critical`, `High`, `Medium`, `Low`, `Info` + CVSS v3 score (`0.0`–`10.0`).
  - **Affected Component:** Package name & installed version (e.g., `commons-io 2.11.0`) + **Fix version** (e.g., `2.14.0`).
  - **Status Lifecycle:**
    - **Active** — currently open in the image.
    - **Verified** — confirmed by a reviewer.
    - **Mitigated** — patched (auto-closed by `close_old_findings=true` when a future scan no longer sees it).
    - **False Positive** — marked as not exploitable in your context.
    - **Risk Accepted** — temporarily accepted with a reason and expiry date.
  - **SLA Countdown:** Days remaining before the fix deadline expires.

---

## How `reimport-scan` Ties It All Together

In `blueprints/workloads/microservice/jenkins/Jenkinsfile`, Jenkins calls `POST /api/v2/reimport-scan/` with `auto_create_context=true` and `close_old_findings=true`:

1. If the **Product Type**, **Product**, **Engagement**, or **Test** does not exist yet, DefectDojo auto-creates them.
2. It parses the Trivy JSON report into **Findings** and deduplicates identical CVEs.
3. Any old Finding that is no longer present in the new scan is **automatically marked Mitigated/Closed**.

---

## Core DefectDojo Capabilities (Detailed Reference)

Beyond the 5-level hierarchy and basic triage, DefectDojo provides 11 major AppSec & Vulnerability Management capabilities:

### 1. SLA Engine & Breach Tracking
- **What it does:** Enforces remediation deadlines per severity level (for example: `Critical = 7 days`, `High = 30 days`, `Medium = 90 days`, `Low = 180 days`).
- **How it works:** When a Finding is first discovered, DefectDojo starts its SLA clock (`sla_start_date`) and calculates remaining days (`sla_days_remaining`). If a CVE stays open past the deadline, it is flagged as **SLA Breached**.
- **API:** `/api/v2/sla_configurations/` and `sla_expiration_date` / `sla_days_remaining` on `/api/v2/findings/`.
- **Value in A8S:** Displays clear countdown badges (e.g., `5d left` or `Overdue by 3d`) so developers prioritize urgent CVEs first.

### 2. Product Security Grading (`A`–`F`)
- **What it does:** Automatically calculates an overall letter grade (`A`, `B`, `C`, `D`, `F`) for each Product (workspace/project) based on its active Critical, High, Medium, and Low vulnerability counts.
- **How it works:** Uses configurable point weights per severity so a single Critical CVE lowers the grade much more than several Low findings.
- **API:** `prod_numeric_grade` on `/api/v2/products/`.
- **Value in A8S:** Gives users an instant health score on the **Security Report** overview card, matching the rating aesthetic of **Code Quality**.

### 3. Risk Acceptance Workflow
- **What it does:** Provides a formal, auditable way to temporarily accept a vulnerability when an immediate fix is not possible (e.g., waiting for an upstream library patch or mitigated by a WAF/network policy).
- **How it works:** A reviewer creates a Risk Acceptance record with:
  - **Justification / Decision details** (why it's acceptable),
  - **Owner / Decision maker**,
  - **Optional compensating control**, and
  - **Expiration date** (e.g., 30 or 90 days).
  When the expiration date passes, DefectDojo **automatically re-activates** the Finding so it is never forgotten.
- **API:** `/api/v2/risk_acceptances/`.

### 4. Smart Deduplication
- **What it does:** Prevents alert fatigue by merging identical vulnerabilities instead of creating thousands of duplicate tickets on every Jenkins build.
- **How it works:** Uses deterministic `hash_code` / `unique_id_from_tool` matching (combining CVE ID, package/component, file path, and service) across repeated runs — and can even deduplicate the same CVE reported by **different** scanners (e.g., Trivy + Grype).
- **Value in A8S:** Redeploying 6 microservices 20 times keeps the Finding count accurate rather than multiplying by 20x.

### 5. Component & Dependency Inventory
- **What it does:** Groups all Findings by the exact software package/library and version that introduced them (e.g., `openssl 3.1.0`, `tomcat-embed-core 11.0.x`, `commons-io 2.11.0`).
- **How it works:** Shows total active CVEs per package, severity breakdown, and the target **fix version** from Trivy.
- **API:** `component_name` and `component_version` fields on `/api/v2/findings/` (aggregated by package).
- **Value in A8S:** Lets developers fix 10 CVEs at once by upgrading a single vulnerable dependency or base image.

### 6. Endpoints Inventory
- **What it does:** Maintains a catalog of affected network targets — hostnames, IP addresses, ports, protocols, and URL/API paths — linked to each Finding.
- **How it works:** Primarily populated by DAST and network scanners (OWASP ZAP, Nuclei, Nmap), tracking whether each endpoint has been mitigated.
- **API:** `/api/v2/endpoints/` and `/api/v2/endpoint_status/`.

### 7. 150+ Scanner Parsers
- **What it does:** Normalizes outputs from almost every modern security tool into one unified Finding schema:
  - **Container & IaC:** Trivy, Grype, Checkov, Kube-bench, Hadolint
  - **SAST (Source Code):** SonarQube, Semgrep, Bandit, SpotBugs
  - **SCA / SBOM:** CycloneDX, OWASP Dependency-Check, Snyk, Dependabot
  - **Secrets Detection:** Gitleaks, TruffleHog
  - **DAST (Live App):** OWASP ZAP, Nuclei, Burp Suite
- **Value in A8S:** Even though Jenkins currently uploads **Trivy** scans, the exact same pipeline and UI can ingest SBOM, Secrets, or DAST scans later with zero schema changes.

### 8. Metrics & Executive Analytics
- **What it does:** Tracks security posture trends over time rather than just a single snapshot:
  - **MTTR (Mean Time to Remediate):** Average days from discovery to fix.
  - **Open vs. Closed Velocity:** Are teams fixing vulnerabilities faster than new ones appear?
  - **Severity Trends by Month:** Historical Critical/High/Medium/Low progression.
  - **Top Vulnerable Products & Top CWEs:** Highlights recurring weakness classes (e.g., `CWE-79 XSS`, `CWE-502 Deserialization`).
- **Value in A8S:** Powers the trend charts and KPI cards in the **Security Report** dashboard.

### 9. Exportable Reports
- **What it does:** Generates formatted Executive Summaries and Technical Vulnerability Reports for compliance, audits, or management reviews.
- **Formats:** HTML, PDF, CSV, and JSON — scoped to an entire Product Type, Product, Engagement, or single Test.

### 10. Integrations & Notifications
- **What it does:** Connects security findings directly to developer workflows:
  - **Two-way Issue Tracking:** Automatically creates and syncs tickets with **Jira** or **GitHub Issues**.
  - **Real-time Alerts:** Sends notifications on new Critical/High findings, SLA breaches, or scan completions to **Slack**, **Microsoft Teams**, **Email**, and **Webhooks**.

### 11. RBAC & Full Audit Trail
- **What it does:** Enforces granular access control and records every action taken on a vulnerability:
  - **Roles:** `Reader`, `Writer`, `Maintainer`, and `Owner` scoped per Product Type or per Product.
  - **Audit History:** Logs who verified a finding, marked it False Positive, added a comment/note (`/api/v2/notes/`), or approved a Risk Acceptance — with full timestamps.

### 12. Import History & Re-import Diffs
- **What it does:** Records a full timeline of every `import-scan` and `reimport-scan` execution on a Test.
- **How it works:** For each Jenkins build, DefectDojo stores exact counts of findings **Created** (newly introduced), **Closed** (fixed in this build), **Reactivated** (re-appeared after a previous fix), and **Left Untouched**.
- **API:** `/api/v2/test_imports/`.
- **Value in A8S:** Lets you show exact per-deployment diffs (e.g., `Build #15: +0 new, -4 fixed`) in the **Scan History** tab.

### 13. Finding Groups
- **What it does:** Bundles related findings together into a single logical unit (for example, grouping all 12 CVEs caused by a single outdated `openssl` or `spring-core` package, or grouping by scanner/service).
- **How it works:** Instead of creating 12 separate Jira issues or triaging 12 rows one by one, teams manage and close the entire group together.
- **API:** `/api/v2/finding_groups/`.
- **Value in A8S:** Reduces noise in large microservice scans and pairs naturally with the **Dependencies / Packages** view.

### 14. Engagement Questionnaires & Checklists
- **What it does:** Provides structured security review forms attached to an Engagement before or during a release (e.g., *"Does this service store PII?"*, *"Is JWT auth enforced on all endpoints?"*, *"Are secrets stored in Vault?"*).
- **How it works:** Security leads define reusable question templates; developers answer them per engagement, and unanswered/unassigned questionnaires surface on the main DefectDojo dashboard.
- **API:** `/api/v2/questionnaire_answered_questionnaires/`.

### 15. Regulations & Compliance Mapping
- **What it does:** Maps Products and Findings to formal compliance standards such as **PCI-DSS**, **SOC 2**, **ISO 27001**, **HIPAA**, and **GDPR**.
- **How it works:** Lets security/audit teams filter vulnerabilities by regulation and generate compliance-ready evidence showing which controls are affected.
- **API:** `/api/v2/regulations/`.

### 16. Custom Metadata & Tags
- **What it does:** Lets you attach arbitrary `key: value` metadata (e.g., `workspaceId`, `serviceName`, `gitCommit`, `k8sNamespace`, `cluster`) and free-form tags to Products, Engagements, Tests, and Findings.
- **How it works:** Makes cross-service search, automation, and multi-tenant filtering fast and reliable without overloading names.
- **API:** `/api/v2/metadata/` and `tags` array on `/api/v2/findings/`, `/api/v2/products/`, and `/api/v2/engagements/`.

### 17. Engagement Calendar
- **What it does:** Displays a visual calendar of all active/scheduled Engagements, manual penetration tests, and upcoming **Risk Acceptance expiration dates**.
- **Value:** Helps security teams spot expiring risk waivers before they automatically re-open findings and break CI/CD gates.

### 18. File & Threat Model Attachments
- **What it does:** Allows uploading supporting files — architecture diagrams, threat models, pentest PDFs, exploit proof-of-concepts, or remediation screenshots — directly onto an Engagement or Finding.
- **API:** `/api/v2/files/`.

### 19. Tool Configurations & External Sync
- **What it does:** Stores connection profiles and API credentials for external security/dev tools (Jira, GitHub, SonarQube, Checkmarx, Cobalt, Harbor) inside DefectDojo.
- **How it works:** Allows scheduled API pulls or two-way ticket synchronization without custom glue scripts.
- **API:** `/api/v2/tool_configurations/` and `/api/v2/tool_product_settings/`.

### 20. Full OpenAPI / REST API v2
- **What it does:** Every feature in the DefectDojo web UI is exposed programmatically via `/api/v2/` with interactive Swagger documentation at `/api/v2/oa3/swagger-ui/`.
- **How it works:** Supports token authentication (`Authorization: Token <api_key>`), pagination (`limit`/`offset`), rich query filters, and mutations (`PATCH /api/v2/findings/{id}/`, `POST /api/v2/reimport-scan/`, etc.).
- **Value in A8S:** Powers the Hexagonal Outbound Adapter in `a8s-security-scanner` so the white-labeled **Security Report** UI stays 100% live and real-time.

### 21. ASVS & Security Benchmarks
- **What it does:** Lets teams measure a Product against formal security verification checklists such as **OWASP ASVS** (Application Security Verification Standard — Levels 1, 2, and 3).
- **How it works:** Security engineers check off passed/failed requirements (authentication, session management, cryptography, API validation) and DefectDojo computes a percentage score per benchmark.
- **Value:** Gives auditors a structured maturity score beyond raw CVE counts.

### 22. User & Group Management
- **What it does:** Organizes users into **Groups** (e.g., `Backend Team`, `Security Auditors`, `Workspace-A Members`) and grants RBAC permissions at the group level across Products or Product Types.
- **How it works:** Supports local users as well as enterprise SSO (OAuth2, OIDC, SAML, LDAP) so team access stays synced with your identity provider (e.g., Keycloak).
- **API:** `/api/v2/users/`, `/api/v2/dojo_groups/`, `/api/v2/product_groups/`.

### 23. Credential Manager
- **What it does:** Provides an encrypted vault inside DefectDojo for storing non-production test credentials (such as staging logins, API keys, or SSH keys) linked to a Product or Engagement.
- **How it works:** Keeps DAST/pentest test accounts documented and accessible to authorized reviewers without sharing passwords over chat or email.
- **API:** `/api/v2/credentials/` and `/api/v2/credential_mappings/`.

### 24. System Banner & Announcements
- **What it does:** Allows administrators to display a global banner or announcement across the top of the DefectDojo UI (e.g., maintenance notices, policy updates, or UI migration banners).
- **API:** `/api/v2/system_settings/`.

### 25. DefectDojo Pro (Commercial / Paid Edition Extras)
- **What it adds on top of Open Source:**
  - **Insights Dashboards:** Pre-built executive BI dashboards with cross-organization drill-downs.
  - **Native Connectors:** Zero-script, scheduled cloud/scanner integrations (GitHub Advanced Security, AWS Security Hub, Snyk, Wiz, CrowdStrike, etc.).
  - **Rules Engine & Auto-Triage:** No-code rules that automatically change severity, mark false positives, or route findings based on custom conditions.
  - **Priority Support & Enterprise Scaling:** Dedicated support SLAs and high-throughput ingestion tuning.

---

## Recommended Mapping for the A8S White-Labeled `Security Report` Tab

| DefectDojo Capability | White-Labeled A8S UI Section |
| --- | --- |
| Product Grade + Active Severity Counts + SLA Breaches | **Overview** (KPI Strip, Security Grade, Risk Summary, Monthly Trend) |
| Findings + Triage (`Active`, `Verified`, `False Positive`, `Mitigated`) + Risk Acceptance | **Vulnerabilities** (Filterable Facets, Severity Badges, Fix Version, Triage & Risk Acceptance Drawer) |
| Component Name/Version Aggregation | **Dependencies / Packages** (Top Vulnerable Packages & Recommended Upgrade Versions) |
| Engagements + Tests (`reimport-scan` history) | **Scan History** (Per-Service Scan Timeline, New vs. Fixed Delta) |
| CSV / JSON / Summary Export | **Export Report** Button |

---

## DevSecOps Glossary, Keywords & Acronyms

A quick-reference guide to the security, code quality, compliance, and platform acronyms used across A8S (Code Quality, Security Report, CI/CD, and Cloud Operations).

### 1. Security Scanning Types

| Shortcut | Full Name | Plain-English Meaning | Example Tool |
| --- | --- | --- | --- |
| **SAST** | Static Application Security Testing | Scans your **source code** (without running the app) to catch bugs, code smells, and insecure patterns early. | SonarQube, Semgrep |
| **DAST** | Dynamic Application Security Testing | Attacks your **running application / URL** from the outside to find runtime vulnerabilities (like XSS or broken auth). | OWASP ZAP, Nuclei |
| **SCA** | Software Composition Analysis | Scans **third-party libraries & dependencies** (`pom.xml`, `package.json`, OS packages) for known CVEs. | Trivy, Snyk, Dependency-Check |
| **IaC** | Infrastructure as Code | Scanning/defining cloud & Kubernetes configs (`Dockerfile`, Helm, YAML, Terraform) in code for misconfigurations. | Trivy, Checkov, Hadolint |
| **SBOM** | Software Bill of Materials | A complete "ingredients list" (JSON/XML) of every library and package inside your app or container image. | CycloneDX, Syft |
| **ASPM** | Application Security Posture Management | A central hub that aggregates, deduplicates, grades, and tracks security findings from all scanners in one place. | DefectDojo |

### 2. Vulnerability & Risk Terms

| Shortcut | Full Name | Plain-English Meaning |
| --- | --- | --- |
| **CVE** | Common Vulnerabilities and Exposures | A unique public ID for a specific known security flaw (e.g., `CVE-2025-12345`). |
| **CWE** | Common Weakness Enumeration | The *category* or root cause of a weakness (e.g., `CWE-79` = Cross-Site Scripting, `CWE-89` = SQL Injection). |
| **CVSS** | Common Vulnerability Scoring System | A severity score from **0.0 to 10.0** measuring how dangerous a CVE is (`9.0–10.0` = Critical, `7.0–8.9` = High). |
| **SLA** | Service Level Agreement | The maximum allowed time to fix a vulnerability by severity (e.g., Critical = 7 days, High = 30 days). |
| **MTTR** | Mean Time to Remediate / Recover | Average time it takes a team to fix a vulnerability (or recover a service) from discovery to resolution. |
| **False Positive** | — | A scanner alert that is **not** actually a real vulnerability in your code/context. |
| **Risk Acceptance** | — | Formal, time-limited approval to live with a known CVE temporarily (with justification and expiry date). |
| **Deduplication** | — | Automatically merging identical CVE reports across repeated builds or multiple scanners so you only track each issue once. |
| **Quality Gate** | — | An automated Pass/Fail checkpoint in CI/CD that blocks deployment if code quality or Critical CVEs fail policy. |
| **WAF** | Web Application Firewall | A protective layer in front of web apps/APIs that filters and blocks malicious HTTP traffic (SQLi, XSS, bots). |
| **XSS** | Cross-Site Scripting | A vulnerability (`CWE-79`) where an attacker injects malicious JavaScript into a web page viewed by other users. |
| **SQLi** | SQL Injection | A vulnerability (`CWE-89`) where untrusted input manipulates a database SQL query to read or alter data. |
| **PII** | Personally Identifiable Information | Sensitive user data that can identify a person (name, email, phone, national ID, address, payment info). |
| **PoC** | Proof of Concept | A small demonstration or exploit snippet proving a security vulnerability is real and reproducible. |

### 3. Compliance & Security Standards

| Shortcut | Full Name | Who Requires It |
| --- | --- | --- |
| **PCI-DSS** | Payment Card Industry Data Security Standard | Banks, payment gateways, and any company handling credit/debit cards. |
| **SOC 2** | Service Organization Control 2 | SaaS & cloud platforms proving they securely manage customer data. |
| **ISO 27001** | International Standard for Information Security | Global enterprise security management certification. |
| **HIPAA** | Health Insurance Portability and Accountability Act | Healthcare providers and medical software handling patient data (US). |
| **GDPR** | General Data Protection Regulation | Any company processing personal data of EU residents. |
| **OWASP** | Open Worldwide Application Security Project | Global nonprofit behind the **OWASP Top 10** web/API security risks. |
| **ASVS** | Application Security Verification Standard | OWASP's checklist (Levels 1–3) for auditing an application's authentication, session, crypto, and API security. |

### 4. Platform, Architecture & CI/CD Terms

| Shortcut | Full Name | Plain-English Meaning |
| --- | --- | --- |
| **DevSecOps** | Development + Security + Operations | Integrating automated security checks directly into every CI/CD build instead of waiting until the end. |
| **CI/CD** | Continuous Integration / Continuous Delivery | Automated pipelines (like Jenkins) that build, test, scan, package, and deploy code on every change. |
| **GitOps** | Git-Driven Operations | Storing Kubernetes deployment manifests in Git so tools (like Argo CD) keep clusters synced automatically. |
| **RBAC** | Role-Based Access Control | Permissions assigned by role (`Reader`, `Writer`, `Maintainer`, `Owner`, `Admin`). |
| **PaaS** | Platform as a Service | A cloud platform (like A8S, Vercel, Render) where developers deploy apps without managing raw servers. |
| **SaaS** | Software as a Service | Cloud-hosted software delivered over the browser on a subscription model. |
| **BFF** | Backend for Frontend | A lightweight server layer (e.g., Next.js `/api/*` routes) that adapts backend microservice APIs for the UI. |
| **SSE** | Server-Sent Events | One-way real-time streaming over HTTP (used for live Jenkins build logs in A8S). |
| **MQR** | Multi-Quality Rule Mode | SonarQube's modern classification mapping each issue to **Security**, **Reliability**, or **Maintainability** with impact severities (`Blocker`, `High`, `Medium`, `Low`, `Info`). |
| **Multi-Tenant Isolation** | — | Ensuring each user/workspace can only view and modify its own projects, scans, and findings — never another user's data. |
| **SSO** | Single Sign-On | Logging in once (e.g., via Keycloak) to access multiple apps without re-entering passwords. |
| **OIDC / OAuth2** | OpenID Connect / OAuth 2.0 | Modern token-based authentication & authorization protocols used for SSO and API security. |
| **SAML** | Security Assertion Markup Language | XML-based enterprise SSO protocol commonly used by corporate identity providers. |
| **LDAP** | Lightweight Directory Access Protocol | Protocol for querying corporate user directories (e.g., Active Directory) for login and group membership. |
| **JWT** | JSON Web Token | Compact, cryptographically signed token carrying user identity and roles in API requests. |
| **OpenAPI / Swagger** | OpenAPI Specification | Standard format and interactive web UI (`/swagger-ui/`) for documenting and testing REST APIs. |
| **K8s** | Kubernetes | Container orchestration platform that schedules, scales, heals, and routes microservice workloads. |
| **OCI** | Open Container Initiative | Industry standard format for Docker/container images and registries (like Harbor). |
| **BI** | Business Intelligence | Executive analytics and interactive reporting dashboards for leadership visibility. |

