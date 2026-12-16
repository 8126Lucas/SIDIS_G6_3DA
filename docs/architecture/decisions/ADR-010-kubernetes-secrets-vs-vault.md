# ADR: Secrets from `.env` and Kubernetes Secrets instead of HashiCorp Vault

**Date:** December 15, 2026

**Status:** Accepted (Docker Compose part implemented; Kubernetes Secrets creation pending in #59)

**Author:** Martim Ferreira (1230850)

**Domain:** all services, docker-compose, CI, Kubernetes deployment (WP4, issue #59)

## Context
Before #59 the repository contained secrets in plain text: database and broker credentials (`sidis`, `guest`) as defaults in `application*.properties` and in `docker-compose.yml`, the RabbitMQ Erlang cookie, the gateway's keystore and its password, the retired `auth-service` JWT secret and real JWTs in `.http` files. Anyone with read access to the repository had them.

WP4 asks to remove passwords and keys from Git and to use **Kubernetes Secrets**, created by a script from a local `.env`, with a secret scanner in CI. The system runs today with Docker Compose on five PCs; Kubernetes is being prepared in parallel.

## Decision
1. **No secret in Git.** Configuration only references variables, without default values (`${DB_PASSWORD}`, `${RABBITMQ_PASSWORD}`, `${PKI_STORE_PASSWORD}`, …). Certificates and keystores are generated locally (`pki/out/`, git-ignored).
2. **Single local source: `.env`** on each machine (git-ignored; `.env.example` lists every variable empty).
   * Docker Compose: `docker-compose.yml` passes the values from `.env` to the containers.
   * Kubernetes: a script reads the same `.env` (and `pki/out/`) and creates the Kubernetes **Secrets** in namespace `sidis` (`kubectl create secret ... --dry-run=client -o yaml | kubectl apply -f -`), which the pods consume as environment variables and mounted files. The script and the Secrets are never committed with values.
3. **Gitleaks in CI** (`secret-scan` job) scans the whole history on every run with the default rules plus project rules for literal credentials in `.properties`, `docker-compose*.yml` and `.env.example`. Historical findings that were already removed are listed in `.gitleaksignore`.
4. The history is not rewritten; the old values are considered public and must not be reused.

## Alternatives considered
- **HashiCorp Vault:** rejected for this project. It is the stronger option (dynamic credentials, leases, audit log, automatic rotation, encryption as a service), but it needs a Vault server that must itself be highly available, unsealed after every restart and backed up, plus an agent or client library in every service. For five lab PCs and one Kubernetes cluster this adds an operational system larger than the secrets it would protect, and it would not exist in the Docker Compose deployment without running it there too.
- **Sealed Secrets / SOPS (encrypted secrets committed to Git):** rejected for now; keeps secrets versioned, but needs a controller or key management and the requirement is to keep them out of Git altogether.
- **Cloud secret managers (AWS/GCP/Azure):** not available in the lab environment.
- **Default values in the properties files "only for development":** rejected; they end up being used in the lab and leaked, which is what happened before #59.

## Consequences
- The repository contains no live secret, and CI fails if one is added.
- Each PC (and the machine that creates the Kubernetes Secrets) needs a complete `.env`; a missing variable is only detected when the service uses it (the literal `${VAR}` stays in the configuration).
- Kubernetes Secrets are only base64-encoded in etcd unless the cluster enables encryption at rest, and anyone with `get secret` on the namespace can read them; access must be restricted with RBAC.
- Rotation is manual: change `.env`, re-run the script (or restart Compose), restart the pods. PostgreSQL and RabbitMQ only apply new credentials when their volume is created.
- Moving to Vault later only changes where the values come from; the services already read everything from environment variables and files.
