# Running `a8s-platform` Spring Boot Microservices in VS Code

This guide walks through setting up VS Code to build, run, debug, and manage the **25 runnable Spring Boot microservices** in `a8s-platform` (a 127-module Gradle project) with an IntelliJ-like Services experience.

---

## 1. Prerequisites (System Tools)

Install the following tools on your machine:

- **JDK 21** (e.g., Eclipse Temurin 21) — required by the project's Gradle Java 21 toolchain.
- **Docker Desktop** — to run infrastructure containers (PostgreSQL, Redis, Kafka, etc.).
- **Git** — for repository and config management.
- *(Gradle does not need to be installed globally if you use the project's `gradlew` / `gradlew.bat` wrapper.)*

---

## 2. Install VS Code Extensions

Open **Extensions** (`Ctrl + Shift + X`) and install:

### Core Backend Extensions (Required)
1. **Extension Pack for Java** (`vscjava.vscode-java-pack`) — Java language server, built-in Lombok support, Debugger, Test Runner, and Project Manager.
2. **Spring Boot Extension Pack** (`vmware.vscode-boot-dev-pack`) — Spring Boot Tools (`application.yml` autocomplete), Beans & Endpoint Mappings inspector, and Spring Boot Dashboard.
3. **Gradle for Java** (`vscjava.vscode-gradle`) — Browse and execute Gradle tasks per module.
4. **Launch Sidebar** (by `ArthurVaverko`) — Displays your `.vscode/launch.json` services in a clean sidebar list with 1-click **▶ Run** and **🐞 Debug** buttons on every row.

### Recommended Supporting Extensions
- **Container Tools (Docker)** (`ms-azuretools.vscode-docker`) — Manage Docker Compose services and container logs.
- **YAML** (`redhat.vscode-yaml`) — Validation and autocomplete for `application.yml` and Docker Compose files.
- **PostgreSQL** (`ms-ossdata.vscode-pgsql`) or **Database Client** (`cweijan.vscode-database-client2`) — Inspect databases inside VS Code.
- **Thunder Client** (`rangav.vscode-thunder-client`) or **REST Client** (`humao.rest-client`) — Test API Gateway and microservice endpoints.
- **GitLens** (`eamodio.gitlens`) — Enhanced Git history and blame.

---

## 3. Configure Gradle Optimization (`gradle.properties`)

Because `a8s-platform` has **127 modules**, configure `gradle.properties` in the project root (or in `C:\Users\<YourUser>\.gradle\gradle.properties`) to speed up builds and prevent out-of-memory errors:

```properties
# Gradle Memory & Optimization Settings for a8s-platform (127 modules)
org.gradle.jvmargs=-Xmx4096m -XX:MaxMetaspaceSize=1024m -XX:+UseParallelGC
org.gradle.parallel=true
org.gradle.caching=true
```

> **Note:** Avoid `org.gradle.configureondemand=true` if you encounter cross-module dependency resolution issues with shared modules (`a8s-common-*`). If your machine has 16 GB RAM or less and you run many services at once, lower `-Xmx4096m` to `-Xmx2048m`.

---

## 4. Configure VS Code User Settings (`settings.json`)

Press `Ctrl + Shift + P` → **Preferences: Open User Settings (JSON)** and add:

```json
{
  "java.jdt.ls.vmargs": "-XX:+UseParallelGC -XX:GCTimeRatio=4 -XX:AdaptiveSizePolicyWeight=90 -Dsun.zip.disableMemoryMapping=true -Xmx2G -Xms256m",
  "java.jdt.ls.lombokSupport.enabled": true,
  "debug.toolBarLocation": "docked",
  "debug.openDebug": "neverOpen"
}
```

What these do:
- `java.jdt.ls.vmargs`: Gives the Java Language Server enough memory to index all 127 modules smoothly.
- `java.jdt.ls.lombokSupport.enabled`: Ensures Lombok annotations compile cleanly in VS Code.
- `debug.toolBarLocation: "docked"`: Pins **Restart (`↻`)** and **Stop (`■`)** cleanly instead of floating over your editor tabs.
- `debug.openDebug: "neverOpen"`: Keeps **Launch Sidebar** open when starting a service instead of auto-switching panels.

---

## 5. Why Spring Boot Dashboard Lists Non-Runnable Modules

In a multi-module Gradle project, **Spring Boot Dashboard** detects any subproject that has Spring Boot on its classpath (including shared libraries like `a8s-common-core`, `a8s-common-events`, `a8s-common-security`), even if it has no `@SpringBootApplication` main class.

To scan and list **only** the runnable services in `a8s-platform`, run this command in PowerShell from the project root:

```powershell
Get-ChildItem -Recurse -Filter "*.java" | Select-String -Pattern "@SpringBootApplication" -List | ForEach-Object { $_.Path }
```

Using `.vscode/launch.json` + **Launch Sidebar** ensures you only see the **25 runnable services**.

---

## 6. Create `.vscode/launch.json` (25 Runnable Services + Groups)

Create `.vscode/launch.json` in the root of `a8s-platform` with the following configuration:

```json
{
  "version": "0.2.0",
  "configurations": [
    {
      "type": "java",
      "name": "[Cloud] Eureka Server",
      "request": "launch",
      "mainClass": "co.istad.eurekaserver.EurekaserverApplication",
      "projectName": "eurekaserver",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Cloud] Config Server",
      "request": "launch",
      "mainClass": "co.istad.configserver.ConfigserverApplication",
      "projectName": "configserver",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Cloud] IAM Service",
      "request": "launch",
      "mainClass": "co.istad.iam_service.IamServiceApplication",
      "projectName": "iam-service",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Cloud] Gateway Server",
      "request": "launch",
      "mainClass": "co.istad.gateway_server.GatewayServerApplication",
      "projectName": "gateway-server",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Cloud] Front BFF",
      "request": "launch",
      "mainClass": "co.istad.front_bff.FrontBffApplication",
      "projectName": "front-bff",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Cloud] Admin BFF",
      "request": "launch",
      "mainClass": "co.istad.admin_bff.AdminBffApplication",
      "projectName": "admin-bff",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Core] A8s Agent",
      "request": "launch",
      "mainClass": "co.istad.agent.A8sAgentApplication",
      "projectName": "a8s-agent",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Core] Cluster Main",
      "request": "launch",
      "mainClass": "co.istad.cluster.main.A8sClusterMainApplication",
      "projectName": "a8s-cluster-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Core] DBaaS Command",
      "request": "launch",
      "mainClass": "co.istad.dbaas.main.DbaasCommandMainApplication",
      "projectName": "dbaas-command-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Core] DBaaS Query",
      "request": "launch",
      "mainClass": "co.istad.dbaas.main.DbaasQueryMainApplication",
      "projectName": "dbaas-query-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Core] Git Integration",
      "request": "launch",
      "mainClass": "co.istad.git.main.GitMainApplication",
      "projectName": "git-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Core] Orchestrator",
      "request": "launch",
      "mainClass": "co.istad.orchestrator.main.OrchestratorMainApplication",
      "projectName": "orchestrator-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Core] Provisioner",
      "request": "launch",
      "mainClass": "co.istad.provisioner.A8sProvisionerServiceApplication",
      "projectName": "provisioner-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Core] Workspace Command",
      "request": "launch",
      "mainClass": "co.istad.workspace.main.WorkspaceCommandMainApplication",
      "projectName": "workspace-command-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Core] Workspace Query",
      "request": "launch",
      "mainClass": "co.istad.workspace.main.WorkspaceQueryMainApplication",
      "projectName": "workspace-query-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[DevTools] DNS Ingress",
      "request": "launch",
      "mainClass": "co.istad.dns.main.DnsMainApplication",
      "projectName": "dns-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[DevTools] Secret Manager",
      "request": "launch",
      "mainClass": "co.istad.secret.main.SecretMainApplication",
      "projectName": "secret-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[DevTools] Terminal Console",
      "request": "launch",
      "mainClass": "co.istad.terminal.main.TerminalMainApplication",
      "projectName": "terminal-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Ops] AI Copilot",
      "request": "launch",
      "mainClass": "co.istad.ai.main.AiCopilotMainApplication",
      "projectName": "ai-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Ops] Audit",
      "request": "launch",
      "mainClass": "co.istad.audit.main.AuditMainApplication",
      "projectName": "audit-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Ops] Backup",
      "request": "launch",
      "mainClass": "co.istad.backup.main.BackupMainApplication",
      "projectName": "backup-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Ops] Billing",
      "request": "launch",
      "mainClass": "co.istad.billing.main.BillingMainApplication",
      "projectName": "billing-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Ops] Monitoring Metrics",
      "request": "launch",
      "mainClass": "co.istad.monitoring.main.MonitoringMainApplication",
      "projectName": "monitoring-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Ops] Notification",
      "request": "launch",
      "mainClass": "co.istad.notification.main.NotificationMainApplication",
      "projectName": "notification-main",
      "console": "integratedTerminal"
    },
    {
      "type": "java",
      "name": "[Ops] Security Scanner",
      "request": "launch",
      "mainClass": "co.istad.security.main.SecurityScannerMainApplication",
      "projectName": "security-main",
      "console": "integratedTerminal"
    }
  ],
  "compounds": [
    {
      "name": "Group 1: Spring Cloud Core (Eureka + Config + IAM)",
      "configurations": [
        "[Cloud] Eureka Server",
        "[Cloud] Config Server",
        "[Cloud] IAM Service"
      ],
      "stopAll": true
    },
    {
      "name": "Group 2: Spring Cloud Edge (Gateway + BFFs)",
      "configurations": [
        "[Cloud] Gateway Server",
        "[Cloud] Front BFF",
        "[Cloud] Admin BFF"
      ],
      "stopAll": true
    },
    {
      "name": "Group 3: DevTools Services",
      "configurations": [
        "[DevTools] DNS Ingress",
        "[DevTools] Secret Manager",
        "[DevTools] Terminal Console"
      ],
      "stopAll": true
    }
  ]
}
```

> **Git Tip:** Decide with your team whether to commit `.vscode/launch.json` (helpful for everyone using VS Code) or add `.vscode/launch.json` to `.gitignore` for personal use only.

---

## 7. Running, Debugging, Restarting & Stopping Services

### Using Launch Sidebar (Recommended)
1. Click the **rocket icon** (**Launch Sidebar**) in VS Code's left Activity Bar.
2. Start services in order:
   1. `[Cloud] Eureka Server` *(wait until port `8761` is up)*
   2. `[Cloud] Config Server` *(wait until port `8888` is up)*
   3. `[Cloud] IAM Service`
   4. Edge services (`Gateway Server`, `Front BFF`, `Admin BFF`) and any `[Core]`, `[DevTools]`, or `[Ops]` services you need.
3. **Hover over any service row** to use its buttons:
   - **▶ Play**: Run without debugging *(faster, uses less RAM)*.
   - **🐞 Bug**: Run with debugger *(breakpoints enabled)*.
4. Whenever you edit `.vscode/launch.json`, click **↻ Refresh** at the top of **Launch Sidebar**.

### IntelliJ-Style Running Services View (Optional)
1. Open **Run and Debug** (`Ctrl + Shift + D`).
2. Drag the **CALL STACK** header onto the **Launch Sidebar** rocket icon (or down into the bottom panel next to **Terminal**).
3. Now you have **Start / Debug** in Launch Sidebar and **Restart (`↻`) / Stop (`■`)** for every running service in Call Stack.

### Useful Keyboard Shortcuts

| Action | Shortcut |
|---|---|
| Start with Debug | `F5` |
| Start without Debug *(less RAM)* | `Ctrl + F5` |
| Restart active service | `Ctrl + Shift + F5` |
| Stop active service | `Shift + F5` |
| Stop **all** running services | `Ctrl + Shift + P` → **Debug: Stop All** |

---

## 8. Troubleshooting

### Port Already in Use (e.g., Port `8888` or `8761`)
In PowerShell:
```powershell
# Find the process using port 8888
Get-NetTCPConnection -LocalPort 8888 -State Listen | Select-Object LocalPort, OwningProcess

# Kill it by PID
Stop-Process -Id <PID> -Force

# Or check & kill in one command
Get-NetTCPConnection -LocalPort 8888 -State Listen | ForEach-Object { Stop-Process -Id $_.OwningProcess -Force }
```

### Lombok / MapStruct Red Underlines or Missing Classes
Press `Ctrl + Shift + P` → run **Java: Clean Java Language Server Workspace** → click **Restart and Delete**.

### Inspecting Live Beans & Endpoints
Open the **Spring Boot Dashboard** (green leaf icon in the left Activity Bar) while services are running to inspect live **Beans** and **Endpoint Mappings**.
