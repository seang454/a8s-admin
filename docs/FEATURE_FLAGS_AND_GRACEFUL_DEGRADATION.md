# Feature Flags, Kill Switches & Graceful Degradation

This document describes the architectural and UI patterns used to safely disable or degrade optional microservices (such as `billing-service`, `security-scanner`, or `ai-copilot-service`) without crashing the rest of the A8S platform.

---

## 1. Core Pattern Terminology

| Layer | Pattern Name | Purpose |
|---|---|---|
| **Architecture / Config** | **Feature Flag / Feature Toggle (Kill Switch)** | Turn an entire module or service ON/OFF dynamically via central config/DB without redeploying or restarting services. |
| **Microservices Resilience** | **Graceful Degradation** | Keep the rest of the platform running normally when one service is disabled or offline, showing clean fallback states instead of errors. |
| **Authorization / Quotas** | **Plan Entitlement / Capability Gating** | Restrict features or quotas based on subscription tier (e.g. Free vs Pro). |
| **Frontend UI / UX** | **Disabled State** | Render buttons unclickable (`disabled`, muted styling, `cursor-not-allowed`) paired with a tooltip explaining why. |

---

## 2. What A8S Currently Uses

1. **Circuit Breaker + Fallback (`gateway-server.yml`)**:
   - Core routes (`clusters`, `workspaces`, `dbaas`, `pipelines`) use Spring Cloud `CircuitBreaker` + `fallbackUri` to isolate failures.
2. **Plan Entitlement Gating (`a8s-common-security`)**:
   - `PlanEntitlementGuard` enforces per-plan limits (e.g., max monthly security scans) and returns `402 Payment Required` when limits are reached.
3. **Graceful UI Fallbacks & Disabled States (`a8s-frontend`)**:
   - Views like **Code Quality** and **Security Report** render actionable empty/retry cards when upstream services are unavailable, and action buttons disable when their backing data or link is missing.

**Future Addition:** A centralized **Capabilities / Feature Flag API** combining manual Admin Kill Switches with live Eureka service health.

---

## 3. Combined Architecture Flow

```mermaid
flowchart LR
    Admin["Admin Dashboard"] -->|"1. Toggle billing = OFF"| Flags["Feature Flags Store<br/>(DB / Redis / Config)"]
    Eureka["Eureka Registry"] -->|"2. Live health:<br/>billing-service UP/DOWN"| StatusAPI["Gateway / Capabilities API<br/>GET /api/v1/system/capabilities"]
    Flags --> StatusAPI
    StatusAPI -->|"3. { billing: enabled && healthy }"| UI["a8s-frontend<br/>(Billing / Upgrade buttons)"]
    UI -->|"If false: disable button + tooltip"| User["User sees clean disabled state"]
    GW["gateway-server Filter"] -.->|"4. Blocks direct API calls<br/>if billing flag = OFF (503)"| Billing["billing-service"]
```

---

## 4. Flow 1 — Feature Flag / Kill Switch (Service Stays Running)

You do **not** have to stop the microservice to disable a feature:

1. **Admin flips `billing = OFF`** in Admin Settings (persisted in DB/Redis — no code change, no restart).
2. **`a8s-frontend` reads `GET /api/v1/system/capabilities`** (cached briefly or pushed via SSE):
   ```json
   {
     "billing": {
       "enabled": false,
       "healthy": true,
       "reason": "Temporarily disabled for maintenance"
     },
     "codeQuality": {
       "enabled": true,
       "healthy": true
     }
   }
   ```
3. **Frontend reacts automatically**:
   - Billing / Upgrade buttons render as `disabled` with a tooltip showing `reason`.
   - Users never hit broken pages or raw `500` errors.
4. **Backend protection (`gateway-server`)**:
   - A Gateway filter checks the flag before forwarding to `lb://billing-service`, returning `503 Service Unavailable` (`"Billing is currently disabled"`) even for direct API calls.
5. **Instant recovery**: Flipping `billing = ON` restores UI buttons and API traffic within seconds with **zero service restart**.

---

## 5. Flow 2 — Health-Based Graceful Degradation (When a Service Is Stopped)

If you **do** stop `billing-service` (e.g., to save RAM/CPU during development, or if the service crashes):

1. **Eureka** automatically detects the stopped instance and marks `billing-service` as `DOWN` (or evicts it from the registry).
2. **`GET /api/v1/system/capabilities`** inspects Eureka (`DiscoveryClient.getInstances("billing-service")`):
   - Sees `0` healthy instances and returns:
     ```json
     {
       "billing": {
         "enabled": true,
         "healthy": false,
         "reason": "Billing service is currently offline"
       }
     }
     ```
3. **Frontend disables the Billing button automatically** while Projects, Deployments, Code Quality, Logs, and Architecture continue working normally.
4. As soon as `billing-service` starts back up and re-registers with Eureka, `healthy` flips back to `true` and the Billing UI becomes clickable automatically.

---

## 6. Combined Availability Rule

In the frontend, any module-dependent button or tab should check **both** flags:

```ts
const isBillingAvailable =
  capabilities.billing.enabled && capabilities.billing.healthy;
```

- **`enabled` (Kill Switch)**: Manual control by platform admins without stopping servers.
- **`healthy` (Eureka Health)**: Automatic protection when a service is stopped or down.
