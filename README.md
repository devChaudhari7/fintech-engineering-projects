# Fintech engineering projects

[![payments-ci](https://github.com/devChaudhari7/fintech-engineering-projects/actions/workflows/payments-ci.yml/badge.svg)](https://github.com/devChaudhari7/fintech-engineering-projects/actions/workflows/payments-ci.yml)

Practice projects that build a small payments platform the way an application team in a bank works on
one: tested, measured, and operated (pipelines, containers, Kubernetes, runbooks). Every account, name
and IBAN in them is synthetic.

| Project | What it is | Main tools |
|---|---|---|
| [p01-ledger-core](p01-ledger-core/README.md) | A framework-free double-entry ledger that moves money exactly, atomically and at most once per request, without deadlocks | Java 21, JUnit 5 |
| [p02-payments-api](p02-payments-api/README.md) | A payments API on that ledger: validation, idempotency, a circuit breaker in front of core banking, an outbox to Kafka, an end-of-day batch job, alerts | Spring Boot 3, PostgreSQL, Kafka, Keycloak, Resilience4j, Prometheus, Grafana |
| [p03-payments-delivery](p03-payments-delivery/) | The payments API through a full delivery lifecycle: protected main, CI with security scans, a multi-stage image on GHCR, Kubernetes, failure drills and a runbook | GitHub Actions, Docker, Trivy, kind, Angular |

Each project has a README (the problem, the architecture, how to run it in two commands, the measured
results and their limits) and a STUDY_GUIDE (the walkthrough, the reasons behind each decision, a glossary
and interview questions).
