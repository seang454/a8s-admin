# DevSecOps Tools Guide — Complete & Easy-to-Understand Reference

> **What is DevSecOps?**
> **DevSecOps** = **Dev**elopment + **Sec**urity + **Op**erations.
> Instead of waiting until *after* an app is live to check for security bugs, DevSecOps puts **automated security checks at every step** — from the developer's laptop all the way to the running Kubernetes cluster.

Think of it like **airport security**:
- **Ticket & ID check** before you enter (Pre-commit / Secret scanning)
- **X-ray of your bag** (SAST & SCA scanning your code and libraries)
- **Tamper-proof seal** on checked luggage (Image signing with Cosign)
- **Boarding gate check** before getting on the plane (Kubernetes admission controllers like Kyverno)
- **Security cameras & guards inside the airport** (Runtime monitoring like Falco)
- **Central security command center** where every alert is tracked (DefectDojo / ASPM)

---

## End-to-End DevSecOps Pipeline Map

```text
[1. Developer Laptop / Git]     -> Secret Scanning (Gitleaks, TruffleHog, Trivy)
            │
            ▼
[2. Source Code in CI]          -> SAST (SonarQube, Semgrep, CodeQL)
            │
            ▼
[3. Libraries & Packages]       -> SCA & SBOM (Trivy, Syft/Grype, Dependency-Track)
            │
            ▼
[4. Docker Image & Registry]    -> Container Scan & Signing (Trivy, Harbor, Cosign, Dockle)
            │
            ▼
[5. Helm / YAML / Terraform]    -> IaC & K8s Policy (Trivy, Checkov, Kubescape, Kyverno)
            │
            ▼
[6. Staging / Live URL]         -> DAST (OWASP ZAP, Nuclei, Burp Suite)
            │
            ▼
[7. Running Pods in Cluster]    -> Runtime Security (Falco, Tetragon, KubeArmor)
            │
            ▼
[8. Secrets & Certificates]     -> Vault, External Secrets Operator, Cert-Manager
            │
            ▼
[9. Central Command Center]     -> ASPM / Aggregation (DefectDojo + A8S Security Report UI)
```

---

## 1. Pre-Commit & Secret Scanning
**When it runs:** On the developer's laptop (before `git push`) and as the very first step in CI/CD.

**What problem it solves:**
Developers sometimes accidentally commit an AWS key, database password, Stripe key, or GitHub token into Git. Once pushed to GitHub, bots find and steal leaked keys in **under 60 seconds**. Secret scanners catch passwords/tokens **before** they ever reach production or get baked into a Docker image.

- **What A8S already has:** `Trivy` (`trivy fs --scanners secret --offline-scan`) running fail-fast before every Docker build in Jenkins.

### More tools in this category
| Tool | Easy Explanation | Real-World Example |
| :--- | :--- | :--- |
| **Gitleaks** | Super-fast open-source scanner that checks both new commits and **old Git history** for passwords, API keys, and private keys. | Runs in 1 second on `git commit` and blocks the commit if it sees `ghp_...` or `AKIA...`. |
| **TruffleHog** | Not only finds leaked keys, it **tests whether the key is still active** by safely checking the provider API. | Tells you: *"This AWS key was found in `config.yml` AND it is currently ACTIVE — revoke it immediately!"* |
| **Detect-Secrets** | Created by Yelp. Lets you record a "baseline" of existing fake/test strings so developers only get blocked on **brand-new** accidental secrets. | Ignores a dummy test password in `mock-test.json`, but blocks a real DB password added today. |

---

## 2. SAST (Static Application Security Testing)
**When it runs:** In CI/CD right after code is pushed (reads your **source code** without running the app).

**What problem it solves:**
SAST reads your Java, TypeScript, Python, or Go code line-by-line like an expert security reviewer. It catches coding mistakes *you* wrote — such as SQL Injection, XSS, hardcoded passwords, weak encryption (`MD5`), or null-pointer bugs — **before the app is even compiled or deployed**.

- **What A8S already has:** `SonarQube` (integrated into Jenkins + white-labeled in the A8S **Code Quality** tab).

### More tools in this category
| Tool | Easy Explanation | Real-World Example |
| :--- | :--- | :--- |
| **Semgrep** | Fast, lightweight scanner supporting 30+ languages. Super easy to write your own custom security rules in YAML. | Write a 5-line rule: *"Never allow `Runtime.getRuntime().exec()` in any Spring controller."* |
| **CodeQL** | Built by GitHub. Treats your code like a database and traces **data flow** (called *taint analysis*) from an HTTP request all the way to a SQL query. | Tracks `req.getParameter("id")` across 4 Java classes and proves it reaches `statement.executeQuery(...)` unsanitized. |
| **Snyk Code / Checkmarx / Veracode / Fortify** | Enterprise commercial SAST suites with deep compliance reporting (PCI-DSS, HIPAA, ISO 27001) and IDE plugins. | Used by banks and large enterprises that need formal auditor-signed SAST reports. |

---

## 3. SCA & SBOM (Dependencies & Software Supply Chain)
**When it runs:** During build/packaging in CI/CD (and continuously re-checked daily).

**What problem it solves:**
Modern apps are **80% open-source libraries** (`pom.xml`, `package.json`, `requirements.txt`, OS packages). Even if your own code is 100% bug-free, a single vulnerable library (like **Log4Shell** in `log4j` or an old `openssl` package) can let attackers hack your server.
- **SCA (Software Composition Analysis)** checks every library version against public CVE vulnerability databases.
- **SBOM (Software Bill of Materials)** is like the **"nutrition/ingredients label"** on food — a standardized JSON file (CycloneDX or SPDX) listing every single library and version inside your app.

- **What A8S already has:** `Trivy` (scans Maven/npm/OS packages) + **Dependencies tab** + **CycloneDX 1.5 SBOM export** in the A8S Security Report UI.

### More tools in this category
| Tool | Easy Explanation | Real-World Example |
| :--- | :--- | :--- |
| **Syft + Grype (Anchore)** | **Syft** creates the SBOM (ingredients list); **Grype** scans that SBOM for CVEs. Clean two-tool workflow. | Generate `sbom.json` once at build time, then re-scan it every night with Grype without rebuilding the app. |
| **OWASP Dependency-Track** | A server that stores all your SBOMs and **automatically alerts you** the moment a brand-new CVE (Zero-Day) is announced for a library you deployed 3 months ago. | A new Spring Boot CVE drops at 2 AM -> Dependency-Track immediately shows which 4 microservices are affected. |
| **Renovate / Dependabot** | Bots that watch your `pom.xml` / `package.json` and **automatically open Pull Requests** to upgrade vulnerable packages. | Opens a PR: *"Bump `tomcat-embed-core` from 11.0.1 to 11.0.5 (fixes CVE-2026-xxxx)."* |

---

## 4. Container & Registry Security + Image Signing
**When it runs:** Right after `docker build`, before `docker push` to Harbor, and before Kubernetes pulls the image.

**What problem it solves:**
A Docker image contains a mini Linux OS (Alpine, Debian, Ubuntu) + Java/Node runtime + your app. Even if your app has 0 bugs, the base OS inside the container can have 50 Critical CVEs, or someone could sneak a tampered image into the registry.

- **What A8S already has:** `Trivy` container image scan + `Harbor` private container registry + Critical fixable CVE build gate in Jenkins.

### More tools in this category
| Tool | Easy Explanation | Real-World Example |
| :--- | :--- | :--- |
| **Cosign (Sigstore)** | Adds a **cryptographic digital signature** to every Docker image built by Jenkins. Kubernetes checks the signature before running the pod. | Even if a hacker steals a Harbor password and pushes a fake image, Kubernetes rejects it because it wasn't signed by Jenkins. |
| **Notary v2** | Another OCI-standard image signing tool (backed by AWS, Microsoft, Docker) for verifying image authenticity. | Ensures only verified, untampered artifacts are promoted from Staging to Production. |
| **Dockle** | A "linter" for Docker images that checks **CIS Docker Benchmark** best practices (not just CVEs). | Warns you: *"Your container runs as `root` user!"* or *"You left `apt` cache / `.env` file inside the image!"* |

---

## 5. IaC & Kubernetes Manifest Security
**When it runs:** Before deploying Helm charts, Kubernetes YAML, or Terraform — AND inside Kubernetes at deploy time.

**What problem it solves:**
A single misconfigured YAML line (like `privileged: true`, `hostNetwork: true`, open S3 bucket, or missing CPU/memory limits) can let an attacker escape a container and take over the entire Kubernetes node.

- **What A8S already has:** `Trivy` (`--scanners misconfig`) checking Dockerfiles and configuration files.

### More tools in this category
| Tool | Easy Explanation | Real-World Example |
| :--- | :--- | :--- |
| **Checkov** | Scans Terraform, Helm, Kubernetes YAML, and Dockerfiles against **1,000+ built-in security rules** (CIS, SOC 2, PCI-DSS). | Catches *"K8s Deployment has no `readOnlyRootFilesystem: true`"* or *"Terraform RDS database is publicly accessible."* |
| **Kubescape** | Built specifically for Kubernetes. Audits both YAML files and **live clusters** against NSA/CISA and MITRE ATT&CK guidelines. | Gives your cluster a clear risk score and points out overly permissive RBAC roles (`cluster-admin`). |
| **Kyverno / OPA Gatekeeper** | **Kubernetes Admission Controllers** — think of them as **bouncers at the door of Kubernetes**. Even if someone bypasses Jenkins and runs `kubectl apply`, Kyverno blocks bad pods from starting. | Automatically rejects any Pod that runs as `root`, uses `:latest` tag, or has an unsigned image. |

---

## 6. DAST (Dynamic Application Security Testing)
**When it runs:** **After** the app is deployed to a staging/test environment (tests the **live running URL / API** from the outside, like a real hacker).

**What problem it solves:**
SAST reads code, but some bugs only show up when the app is actually running — like missing HTTPS security headers, broken authentication/CORS, exposed `/actuator/env` endpoints, or SQL injection through live API routes.

- **What A8S already has:** *(Not yet added — this is one of the highest-value next additions, and its reports plug straight into DefectDojo!)*

### More tools in this category
| Tool | Easy Explanation | Real-World Example |
| :--- | :--- | :--- |
| **OWASP ZAP** | The #1 free open-source web & API penetration scanner. Crawls your app (or OpenAPI/Swagger spec) and safely tests for SQLi, XSS, CSRF, and missing headers. | Runs against `https://staging.seang.shop/api` and reports missing `Strict-Transport-Security` or reflected XSS. |
| **Nuclei (ProjectDiscovery)** | Ultra-fast scanner powered by thousands of community YAML templates. Checks for known CVEs, exposed admin panels, misconfigured Spring Boot Actuators, and API flaws. | Instantly detects if `/actuator/heapdump` or `/.git/config` is accidentally exposed to the internet. |
| **Burp Suite Enterprise** | The gold-standard commercial web pentesting tool used by professional security engineers worldwide. | Deep automated scanning of complex single-page apps (React/Next.js) and authenticated API workflows. |

---

## 7. Runtime Security & Threat Detection (Inside Kubernetes)
**When it runs:** **24/7 while your containers are running in production.**

**What problem it solves:**
Even if your code, image, and YAML passed every scan, an attacker could exploit a **brand-new Zero-Day** tomorrow. Runtime security watches what processes are actually doing inside your live containers at the Linux kernel level.

- **What A8S already has:** *(Not yet added — enterprise Phase 3 enhancement.)*

### More tools in this category
| Tool | Easy Explanation | Real-World Example |
| :--- | :--- | :--- |
| **Falco (CNCF)** | The standard open-source "security camera" for Kubernetes. Watches Linux syscalls in real time and sends instant alerts on suspicious behavior. | Alerts Slack/PagerDuty immediately if someone runs `kubectl exec /bin/sh` in a prod pod, reads `/etc/shadow`, or spawns a crypto miner. |
| **Tetragon (Cilium)** | Next-gen **eBPF** kernel security tool. Unlike Falco (which mainly alerts), Tetragon can **kill the malicious process inside the Linux kernel instantly** before damage happens. | A hacked Java process tries to open a reverse shell (`bash -i`) -> Tetragon kills the process in microseconds. |
| **KubeArmor** | Enforces least-privilege runtime policies inside containers (controlling which files, binaries, and network sockets a container is allowed to touch). | Locks a microservice container so only `/usr/bin/java` can ever execute — blocking `curl`, `wget`, or `sh`. |

---

## 8. Secrets Management & Identity / Certificates
**When it runs:** Continuously inside the platform infrastructure.

**What problem it solves:**
Plain Kubernetes `Secret` objects are only base64-encoded (not truly encrypted) and static database passwords rarely get rotated. Secrets managers store credentials encrypted, audit every read, and rotate passwords automatically.

### Popular tools in this category
| Tool | Easy Explanation | Real-World Example |
| :--- | :--- | :--- |
| **HashiCorp Vault** | Enterprise digital safe for passwords, API keys, and encryption keys. Can generate **short-lived dynamic DB credentials** that expire automatically after 1 hour. | Every microservice pod gets its own temporary PostgreSQL username/password; if leaked, it expires automatically. |
| **External Secrets Operator (ESO)** | A Kubernetes controller that safely syncs secrets from Vault, AWS Secrets Manager, or GCP Secret Manager into your cluster pods. | You store secrets once in Vault; ESO keeps all Kubernetes namespaces synced automatically without committing secrets to GitOps. |
| **Cert-Manager** | Automates TLS/SSL (HTTPS) certificates inside Kubernetes using Let's Encrypt or an internal CA. | Automatically creates and renews HTTPS certificates before they expire — zero "expired SSL certificate" outages. |

---

## 9. ASPM / Vulnerability Aggregation (Single Pane of Glass)
**When it runs:** Continuously collects results from **all** scanners above into one unified dashboard.

**What problem it solves:**
If you run Trivy, SonarQube, OWASP ZAP, Checkov, and Gitleaks, you end up with 5 different dashboards and thousands of duplicate alerts. An **ASPM (Application Security Posture Management)** platform combines every scanner into one place, deduplicates findings, tracks fix deadlines (SLAs), and manages Risk Acceptance & audit trails.

- **What A8S already has:** `DefectDojo` + the white-labeled **A8S Security Report UI** (Overview, Vulnerabilities, Dependencies/SBOM, Scan History, Risk & Export).

### More tools in this category
| Tool | Easy Explanation | Real-World Example |
| :--- | :--- | :--- |
| **DefectDojo** *(in A8S)* | #1 open-source vulnerability management hub supporting 150+ scanners, SLA tracking, deduplication, and multi-tenant products. | Combines Trivy + ZAP + Gitleaks findings per user workspace and powers the A8S Security Report UI. |
| **Dependency-Track** | Specialized open-source platform focused deeply on **SBOM & supply-chain** continuous monitoring. | Tracks license compliance (GPL vs MIT) + daily CVE alerts across every SBOM. |
| **Wiz / Snyk AppRisk / Aikido / ArmorCode** | Commercial enterprise ASPM platforms that correlate code + cloud + Kubernetes runtime risks together. | Highlights: *"This Critical CVE is in a container that is ALSO publicly exposed to the internet -> fix this one first!"* |

---

## Quick Summary Table

| # | Stage | What It Protects | A8S Already Has | Top Additional Tools |
| :-: | :--- | :--- | :--- | :--- |
| 1 | **Secret Scanning** | Leaked passwords & API keys | Trivy (`secret`) | Gitleaks, TruffleHog, Detect-Secrets |
| 2 | **SAST** | Bugs in *your* source code | SonarQube | Semgrep, CodeQL, Snyk Code |
| 3 | **SCA & SBOM** | Vulnerable 3rd-party libraries | Trivy + CycloneDX SBOM | Syft + Grype, Dependency-Track, Renovate |
| 4 | **Container & Registry** | OS CVEs & tampered Docker images | Trivy + Harbor | Cosign (Sigstore), Notary v2, Dockle |
| 5 | **IaC & K8s Policy** | Dangerous YAML / root containers | Trivy (`misconfig`) | Checkov, Kubescape, Kyverno, OPA Gatekeeper |
| 6 | **DAST** | Live running web/API attacks | *(Planned)* | OWASP ZAP, Nuclei, Burp Suite |
| 7 | **Runtime Security** | Live hackers / Zero-Days in pods | *(Planned)* | Falco, Tetragon, KubeArmor |
| 8 | **Secrets & TLS** | Safe credential rotation & HTTPS | Cert-Manager / K8s Secrets | HashiCorp Vault, External Secrets Operator |
| 9 | **ASPM / Hub** | One dashboard for all scanners | DefectDojo + A8S UI | Dependency-Track, Wiz, Aikido, ArmorCode |

---

## Recommended Next Steps for A8S Platform

1. **Already Live (Strong Foundation):**
   - `SonarQube` (SAST) + `Trivy` (Secrets, SCA, Misconfig, Container) + `Harbor` (Registry) + `DefectDojo` (ASPM) + White-Labeled **A8S Code Quality & Security Report UI**.
2. **Easy High-Impact Additions (Phase 2):**
   - **Kyverno** in Kubernetes — automatically block root/privileged pods in user workspaces.
   - **Cosign** in Jenkins + Kyverno verification — guarantee clusters only run images built by your Jenkins.
   - **OWASP ZAP / Nuclei** — run a quick DAST scan after ArgoCD deploys a staging service and push results straight into **DefectDojo** (they will automatically appear in your existing A8S Security Report UI!).
3. **Enterprise Runtime Protection (Phase 3):**
   - **Falco** (or **Tetragon**) for real-time pod intrusion detection.
   - **HashiCorp Vault + External Secrets Operator** for dynamic, auto-rotated database credentials.

---

## Quick DevSecOps Glossary (Acronyms Made Simple)

| Term | Stands For | Plain-English Meaning |
| :--- | :--- | :--- |
| **Shift-Left** | — | Finding security bugs *early* (on laptop / in CI) when they are cheap and fast to fix, instead of after production deployment. |
| **SAST** | Static Application Security Testing | Scanning **source code** while it is sitting still (not running). |
| **DAST** | Dynamic Application Security Testing | Attacking a **live running URL/API** from the outside like a hacker. |
| **SCA** | Software Composition Analysis | Checking **third-party libraries** (`pom.xml`, `package.json`) for known CVEs. |
| **SBOM** | Software Bill of Materials | Complete "ingredients list" (CycloneDX / SPDX) of every package inside an app. |
| **IaC** | Infrastructure as Code | Configuration files that build infrastructure (Terraform, Helm, Kubernetes YAML, Dockerfiles). |
| **CVE** | Common Vulnerabilities and Exposures | A public ID number for a known security vulnerability (e.g., `CVE-2026-140044`). |
| **Zero-Day** | — | A brand-new vulnerability that attackers discover before a patch exists. |
| **Admission Controller** | — | A gatekeeper inside Kubernetes (like Kyverno) that approves or blocks pods before they are allowed to start. |
| **eBPF** | Extended Berkeley Packet Filter | Modern Linux kernel technology that lets tools like Tetragon monitor and block attacks at ultra-high speed with minimal CPU overhead. |
| **ASPM** | Application Security Posture Management | A central hub (like DefectDojo) that collects, deduplicates, and tracks alerts from all security scanners in one place. |
