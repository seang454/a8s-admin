# A8S Multi-Service Saga & Compensation Architecture

## Overview
Because A8S is a microservices platform where each service owns its own database (`workspace`, `orchestrator`, `dbaas`, `cluster`, `iam`, `billing`), a single local `@Transactional` annotation **cannot** roll back changes across service boundaries.

To prevent orphan records, locked project names, and leaked cloud VMs when a downstream step fails, A8S uses a **Hybrid Saga Architecture**:
- **Flows 1, 2, 5 — Synchronous REST Orchestration Saga:** Used when the UI waits for an immediate response (e.g. `queueItemId` for Jenkins logs or user onboarding). If Step 2 fails or times out, the orchestrator service runs an immediate `try/catch` compensating rollback.
- **Flows 3, 4 — Hybrid / Event-Driven Saga (Axon `4.13.0` + Axon-Kafka `4.12.0`):** Immediate compensation on synchronous provisioning failures (e.g. `DatabaseDeploymentApplicationServiceImpl`), plus asynchronous event-driven handling for long-running cluster/DB operations.

## Current Implementation Status

| Flow | Services | Compensation Implemented | Exact Files |
| --- | --- | --- | --- |
| **Flow 1: Microservice Canvas Deploy** | `workspace-command` → `orchestrator-service` → `Jenkins` | **Implemented (REST Saga):** Rolls back `deleteProject(created.getId())` if `triggerOrchestratorDeploy(...)` returns non-2xx on `POST /api/v1/projects/microservices` | `MicroserviceCanvasController.java`, `DeleteProjectUseCase.java`, `WorkspaceCommandApplicationServiceImpl.java` |
| **Flow 2: Monolithic Deploy** | `workspace-command` → `orchestrator-service` → `Jenkins` | **Ready / Pattern defined:** Project creation in `ProjectCommandController.java`; add compensating delete if synchronous pipeline trigger is attached | `ProjectCommandController.java` |
| **Flow 3: Database Deployment** | `dbaas-command` → `Fabric8 K8s` / `GitOps` | **Implemented (Sync Saga) + Kafka-ready:** `repositoryPort.deleteById(databaseId)` if `k8sProvisioningPort.provisionDatabaseInstance(...)` throws | `DatabaseDeploymentApplicationServiceImpl.java` |
| **Flow 4: Cluster Provisioning & Bootstrap** | `a8s-cluster` → `a8s-provisioner` → `Argo CD` | **Implemented (State + Cancel):** `cancelBootstrap(clusterId)` on delete and `DEGRADED` status on bootstrap failure (`completeAgentBootstrap`) | `ClusterApplicationServiceImpl.java` |
| **Flow 5: User Signup & Workspace Onboarding** | `iam-service` → `workspace-command` → `billing-service` | **Implemented (Idempotent):** `buildBootstrapResponse` uses idempotent `findFirst().orElseGet(...)` workspace creation | `WorkspaceCommandController.java` |

---

## Shared Configuration

### 1. REST Client Timeouts (Flows 1, 2, 5)
Match downstream `RestTemplate` / `WebClient` timeouts to `gateway-server.yml` (`response-timeout: 60s`):
```yaml
a8s:
  saga:
    rest:
      connect-timeout-ms: 5000
      read-timeout-ms: 55000
```

### 2. Kafka Topics & Consumer Group (Flows 3, 4)
```yaml
spring:
  cloud:
    stream:
      kafka:
        binder:
          brokers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}
      bindings:
        sagaEvents-out-0:
          destination: a8s.saga.events
        sagaEvents-in-0:
          destination: a8s.saga.events
          group: ${spring.application.name}-saga-group
```

---

## Flow 1 — Microservice Canvas Deploy (REST Saga)
**Services:** `workspace-command` (`MicroserviceCanvasController.java`) → `orchestrator-service` → `Jenkins`

```mermaid
sequenceDiagram
    actor User
    participant WC as workspace-command
    participant ORCH as orchestrator-service
    participant JK as Jenkins

    User->>WC: POST /api/v1/projects/microservices
    WC->>WC: 1. Create Project (status = DEPLOYING)
    WC->>ORCH: 2. POST /api/v1/pipelines/microservices/deploy
    ORCH->>JK: 3. Queue deploy-microservices job

    alt Happy Path
        JK-->>ORCH: 201 Created (queueItemId)
        ORCH-->>WC: 200 OK (queueItemId)
        WC-->>User: 201 Created (redirect to logs)
    else Failure / Timeout in Step 2 or 3
        JK--xORCH: Error / Timeout
        ORCH--xWC: 5xx / ResourceAccessException
        WC->>WC: Compensate: deleteProject(projectId)
        WC-->>User: 502 Bad Gateway (name freed for retry)
    end
```

### Explanation & Configuration
- **Why:** If `createProjectUseCase.createProject(...)` succeeds and `triggerOrchestratorDeploy(...)` fails afterward, the project name becomes stuck in `workspace-command` even though nothing was deployed.
- **Compensation Rule:** Only roll back (`deleteProject(created.getId())`) on **initial creation** (`POST /api/v1/projects/microservices`), **never** on `PUT /{id}/canvas` (redeploy of an existing project).
- **Java Pattern (`MicroserviceCanvasController.java`):**
  ```java
  ProjectAggregate created = createProjectUseCase.createProject(command);
  ResponseEntity<Map<String, Object>> result = triggerOrchestratorDeploy(created, ...);
  if (!result.getStatusCode().is2xxSuccessful()) {
      deleteProjectUseCase.deleteProject(created.getId()); // Compensating rollback
  }
  return result;
  ```

---

## Flow 2 — Monolithic Project Deploy (REST Saga)
**Services:** `workspace-command` (`ProjectCommandController.java`) → `orchestrator-service` → `Jenkins`

```mermaid
sequenceDiagram
    actor User
    participant WC as workspace-command
    participant ORCH as orchestrator-service
    participant JK as Jenkins

    User->>WC: POST /api/v1/projects/monolithic
    WC->>WC: 1. Create Monolith Project
    WC->>ORCH: 2. Trigger monolith pipeline
    ORCH->>JK: 3. Queue monolith build

    alt Happy Path
        JK-->>ORCH: 201 Created
        ORCH-->>WC: 200 OK
        WC-->>User: 201 Created
    else Pipeline Trigger Fails
        ORCH--xWC: 5xx / Timeout
        WC->>WC: Compensate: deleteProject(projectId)
        WC-->>User: 502 Bad Gateway (project name freed)
    end
```

### Explanation & Configuration
- **Target File:** `ProjectCommandController.java` (`/api/v1/projects`, `/api/v1/projects/monolithic`).
- **Compensation Rule:** Wrap pipeline triggering in `try/catch`; if `orchestrator-service` fails on initial project creation, delete the newly created project record so the user can retry immediately with the same name.

---

## Flow 3 — Database Deployment (Kafka Event Saga)
**Services:** `dbaas-command` (`DatabaseDeploymentController.java`, `DbClusterGitOpsController.java`) → `a8s-cluster` / `GitOps`

```mermaid
sequenceDiagram
    actor User
    participant DB as dbaas-command
    participant K as Kafka (a8s.saga.events)
    participant CL as a8s-cluster / a8s-agent

    User->>DB: POST /api/v1/database-deployments
    DB->>DB: 1. Save DB record (PENDING) & generate password
    DB->>K: 2. Publish DatabaseProvisionRequestedEvent
    K->>CL: 3. Consume & apply GitOps / Helm to K8s

    alt Happy Path
        CL->>K: Publish DatabaseProvisionedEvent
        K->>DB: Mark DB status = READY
    else Cluster / GitOps Apply Fails
        CL->>K: Publish DatabaseProvisionFailedEvent(deploymentId, reason)
        K->>DB: Compensate: mark FAILED & release DB name/credentials
    end
```

### Explanation & Configuration
- **Why Kafka:** Provisioning a Postgres/MySQL/MongoDB/Redis instance or HA cluster can take 30–180 seconds; keeping an HTTP request open is fragile.
- **Compensation Action in `dbaas-command`:**
  - On `DatabaseProvisionFailedEvent`, mark the deployment `FAILED` (with failure reason) or soft-delete it so the DB name and quota are released cleanly, and notify the user via `notification-service`.

---

## Flow 4 — Cluster Provisioning & Bootstrap (Kafka Event Saga)
**Services:** `a8s-cluster` (`ClusterController.java`, `AdminClusterController.java`) → `a8s-provisioner-service` → `Argo CD`

```mermaid
sequenceDiagram
    actor User
    participant CL as a8s-cluster
    participant K as Kafka (a8s.saga.events)
    participant PR as a8s-provisioner-service
    participant ARGO as Central Argo CD

    User->>CL: Create / Provision Managed Cluster
    CL->>CL: 1. Save Cluster (PROVISIONING)
    CL->>K: 2. Publish ClusterProvisionRequestedEvent
    K->>PR: 3. Run Terraform + Ansible (create VMs + K3s)

    alt VMs Fail Mid-Provisioning
        PR->>PR: Compensate: terraform destroy (cleanup partial VMs)
        PR->>K: Publish ClusterProvisionFailedEvent(clusterId)
        K->>CL: Compensate: mark Cluster FAILED & refund quota
    else VMs Ready -> Bootstrap & Argo CD
        PR->>K: Publish ClusterNodesReadyEvent
        K->>CL: 4. Bootstrap Traefik/Cert-Manager + Register Argo CD
        alt Argo CD Registration Fails
            CL->>ARGO: Compensate: delete partial Argo CD cluster secret
            CL->>CL: Mark Cluster BOOTSTRAP_FAILED (retryable)
        end
    end
```

### Explanation & Configuration
- **Criticality:** Cloud VMs cost real money if left behind after a failed Ansible/K3s step.
- **2-Stage Compensation:**
  1. **Provisioner stage:** `a8s-provisioner-service` runs `terraform destroy` if VM/K3s setup fails, then emits `ClusterProvisionFailedEvent`.
  2. **Bootstrap stage:** If Argo CD registration fails after VMs are ready, `a8s-cluster` cleans up any partial Argo CD secret and sets status to `BOOTSTRAP_FAILED` (preserving the healthy VMs so the user can click **Re-Bootstrap Cluster** without re-creating VMs).

---

## Flow 5 — User Signup & Workspace Onboarding (REST Saga)
**Services:** `iam-service` (`AuthRegisterController.java`) → `workspace-command` (`WorkspaceCommandController.java`) → `billing-service`

```mermaid
sequenceDiagram
    actor User
    participant IAM as iam-service
    participant WC as workspace-command
    participant BILL as billing-service

    User->>IAM: Register / First SSO Onboarding
    IAM->>IAM: 1. Create User record
    IAM->>WC: 2. Create Default Workspace (idempotent by userId)
    WC->>BILL: 3. Initialize Free Plan Billing Account

    alt Happy Path
        BILL-->>WC: 201 Created
        WC-->>IAM: 201 Created
        IAM-->>User: 201 Created (Onboarding complete)
    else Billing Init Fails
        BILL--xWC: 5xx / Timeout
        WC->>WC: Compensate: deleteWorkspace(workspaceId)
        WC--xIAM: 502 Bad Gateway
        IAM->>IAM: Compensate: rollback/disable incomplete user OR mark ONBOARDING_PENDING
    end
```

### Explanation & Configuration
- **Idempotency + Compensation:**
  - Workspace creation should be **idempotent** (`getOrCreateDefaultWorkspace(userId)`) so if a user retries after a transient failure, they don’t get duplicate default workspaces.
  - If `billing-service` fails to initialize the Free plan entitlement, `workspace-command` deletes the half-initialized workspace so onboarding can retry cleanly.
