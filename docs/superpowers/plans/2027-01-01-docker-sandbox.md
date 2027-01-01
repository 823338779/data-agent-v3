# Remote Docker Sandbox Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace Kubernetes Python jobs with disposable containers on a remote Docker Engine.

**Architecture:** Keep PythonJobRunner and the tool/storage APIs. Use the JDK HTTP client with mutual TLS for Docker Engine API v1.45, a per-run named work volume populated through the archive API, an offline runner and a separate uploader.

**Tech Stack:** Java 17, Spring Boot, JDK HttpClient/SSLContext, Jackson, Commons Compress, Python 3.12, Linux Docker Engine 26+.

**Spec:** `docs/superpowers/specs/2027-01-01-docker-sandbox-design.md`

## Global Constraints

- No Java var, anonymous/member/local classes or nested data types.
- Pure configuration/data types belong to model module, com.dataagent.model.sandbox.
- Keep run_python, PythonJobRunner.run(UUID, String, String), file limits and download behavior.
- No Kubernetes compatibility mode, no local path mounts, no Docker socket in sandbox containers.
- Keep sandbox disabled by default. Production configuration requires HTTPS and PKCS12 identity/trust stores.

## Review Focus

- Failed or timed-out create requests may already have created resources: clean up deterministic names.
- Interruption must still permit cleanup and restore the interrupt flag.
- Script errors and OOM must prevent uploader creation.
- Uploader failure must not expose environment variables or response bodies.
- Script transfer must work with remote volumes and a read-only root filesystem.

### Task 1: Engine execution and configuration

**Files:** Replace KubernetesPythonJobRunner, SandboxK8sProperties and SandboxConfiguration; add DockerEngineClient, DockerPythonJobRunner, PythonScriptArchive and SandboxDockerProperties; replace sandbox tests; update sandbox/pom.xml.

**Interfaces:** Preserve PythonJobRunner.run(UUID runId, String code, String outputPrefix): PythonOutput. DockerEngineClient provides JSON commands, archive upload and framed log reading under a shared monotonic deadline.

- [x] Write Engine HTTP tests for sequencing, container isolation, archive permissions, failures, timeout, cleanup and interruption. Run to observe failure.
- [x] Implement HTTPS/mTLS configuration and Docker Engine requests using bounded request timeouts, generic errors and no retries.
- [x] Implement root-owned script archive, independent work volume, runner network none, read-only uploader mount, total deadline and cleanup.
- [x] Add configuration/TLS tests and run `mvn -pl backend/sandbox -am test`.

### Task 2: Application and deployment migration

**Files:** application.properties; PythonSandboxConfigurationTest; OneShotSandboxIT; deploy/local-k8s -> deploy/docker-sandbox (retain MinIO assets, replace README, remove Kubernetes manifests).

**Interfaces:** Same SandboxResult and authenticated download API; app.sandbox.docker.* supplies Engine URL, PKCS12 paths, resources and uploader connectivity.

- [x] Migrate application configuration tests and opt-in end-to-end test to Docker.
- [x] Update deployment documentation with mTLS preparation, image distribution, storage configuration and explicit failure/crash cleanup limitations.
- [x] Run affected Maven suites, Python runner/uploader tests and available real Docker integration checks.
- [x] Inspect final diff and search active sources for obsolete Kubernetes references; record validation and limitations.

## Validation and review

- Initial Engine test failed because the replacement types did not exist; implemented and passed.
- `mvn -pl backend/app -am clean test` compiled all affected modules; one existing WebSearchToolScopeTest assertion failed. HEAD's unchanged web-search.properties defaults enabled=true, while that test expects false.
- With `WEB_SEARCH_ENABLED=false`, `mvn -pl backend/app -am test`: 409 tests, 0 failures/errors, 61 environment-gated integration tests skipped (348 passed).
- Linux Python runner/uploader suite: 6 passed, using the sandbox image and a read-only source mount. Host Windows invocation was unsuitable due to encoding, import path and Linux filesystem assumptions; no Python source changes were needed.
- OneShotSandboxIT: passed against real local Docker Engine and disposable MinIO, reached through a temporary loopback-only mutual TLS adapter. Repeated after the final cleanup fix; no execution containers or volumes remained. The user's actual remote host was not supplied or contacted.
- Real Engine validation caught local logging-driver compression incompatibility at max-file=1; configured compress=false. MinIO uses both an access network and an internal upload network so published ports work.
- Independent read-only review found one Important issue: interruption during the first cleanup request prevented later deletes. Added `continuesCleanupWhenFirstInterruptedDuringDelete`, observed failure, accumulated interruptions until all deletes complete, and observed pass; final full suite and real Engine test passed afterwards.
- Production boundaries remain as specified: shared host kernel, host-managed volume storage quotas, and manual orphan cleanup after backend crash or connectivity loss. No Kubernetes compatibility mode or extra scheduling service was added.
