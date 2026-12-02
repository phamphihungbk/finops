# ADR 0001 — Single application with business modules

Status: Accepted for Phase 0.

A single deployable Spring Boot application and PostgreSQL database let transfer orchestration and ledger posting share a local transaction. Package boundaries and Spring Modulith tests restrict dependency directions without requiring separate deployables. Modules own data access and expose named APIs where the default module interface is insufficient.

Separate Gradle modules could enforce more boundaries during compilation. Separate services would require distributed coordination for financial writes. Start with one module and review separation when change isolation or deployment independence becomes a concrete need.
