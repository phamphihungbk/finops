# Phase 6.1 design — Reconciliation

## Context

The simulator stores the latest outcome and provider revision per request in process memory. Its authenticated HTTP routes look up known requests on the original instance. FinOps stores immutable intent, provider evidence, and local lifecycle separately. V15 updates the Payment modification time as submission and evidence progress. V17 owns the durable dispatch window and parks unresolved recovery by reason. The operator CLI in Phase 4.3 establishes a precedent for explicit execute grants and attribution from the database login. [Simulator state](../../../../src/main/kotlin/com/finops/payment/internal/SimulatedPaymentProvider.kt) · [V15](../../../../src/main/resources/db/migration/V15__simulated_provider_submission.sql) · [V17](../../../../src/main/resources/db/migration/V17__payment_recovery.sql) · [Operator ADR](../../../../docs/adr/0015-event-failure-recovery.md)

## Goals / Non-Goals

**Goals**

- Explain every result using identified provider and internal captures, verified coverage, and reproducible matching.
- Keep investigation separate from Payment's authority to act on provider evidence.
- Support audited operator dispositions and guarded single-item recovery requeue.

**Non-goals**

- Scheduled runs, reversal export, simulator persistence across process restarts, automatic financial correction, and customer-facing routes.

## Decisions

### Capture an immutable export under a separate credential

Add versioned manifest and page routes to the simulator. Scope a separate credential to the export routes. Keep the existing provider credential and pin checks on live operations. The manifest binds the instance, immutable snapshot identity, capture time, source-local capture order, requested window, attested intervals, and terminal pagination information. Never borrow coverage from a replacement process. Differentiate an empty fully covered interval from a provider with no reliable history for the interval.

Freeze the latest outcome and revision as of capture for each original execution. Stamp first execution when the initial provider record is created and retain the stamp on revision advance. Sort window pages by first execution and request UUID with an immutable row position for stable pagination. Keep the captured lookup data immutable for that snapshot. The page route also serves bounded request-ID lookups against the same capture. It returns matching rows, verified absence within the relevant coverage, or an explicit coverage gap. Candidate paging and keyed lookups use separate cursor or request identities under the same snapshot. Live per-request status would introduce another time boundary during comparison and stays reserved for the existing Payment evidence path.

Bound snapshot lifetime and capacity independently of the configurable window duration, page size, total imported records, and provider request timeout. Reject new captures at capacity. Verify declared coverage and the entire page sequence, including the terminal page and manifest scope. Captured pages beyond an applicable limit cannot supply complete coverage. Preserve affected interval or key details in the gap record.

### Persist provider progress, then freeze internal comparison inputs

Use half-open UTC windows. Stamp immutable FinOps submission start in the guarded start transaction. Preserve a trustworthy dispatch-end fact for close or expiry. V17 clears the window on close, so capture the closure separately from the mutable lease and retry schedule. Accept an original deadline as a bound for an abandoned dispatch when it establishes the end. Treat missing historical timing as unknown. Mutable `updated_at` and job scheduling timestamps cannot manufacture original timing.

An operator starts a run for one original instance and window. In short reconciliation-only transactions, save each validated page and advance the checkpoint together. Bind a window page to its cursor and a key lookup to its canonical bounded request. Compare repeated contents against the committed response. A changed response under the same identity establishes a gap. A lost commit response resumes from durable state. Serialize competing resume attempts at checkpoint commit with the expected cursor and reject inconsistent lineage.

After the window import completes or records its coverage limits, freeze internal candidates and the internal peers of known provider keys in a bounded consistent database capture. Use an immutable capture order tied to the source view used for the rows. A proposed implementation uses a short source-scoped capture gate, then a single Read Committed statement to materialize the required Payment read model and capture metadata from one MVCC snapshot. A single statement also keeps the internal timestamp and the captured evidence revisions correlated. Read through Payment's approved interface and require complete identity checks before concluding absence. Preserve capture times, relevant versions, exact terms, committed evidence, and application state.

Match across windows by original instance and provider request UUID. Use the already frozen local candidates to request any missing provider counterparts from the same frozen snapshot. Save those results under the page transaction protocol before finalizing the input. If that snapshot disappears, retain committed pages and record gaps for the affected keys. A captured window and an outstanding key check have different completeness scopes. Confirm a missing provider record only where the complete coverage for that key can rule out a counterpart as of provider capture and the original dispatch ended strictly before that capture. Confirm a missing internal record only when the frozen internal cross-window check was complete.

Persist both capture inputs, including any gaps needed to reproduce a result. Exact replay uses that stored pair, the original comparison rules and capture times, and no live simulator or Payment reads. Replay uses saved evidence and cannot repeat a finding transition. A fresh comparison has a new run identity and new captures. Short page transactions keep simulator HTTP outside JDBC transaction boundaries and allow interruption without holding payment locks.

### Make findings deterministic and order them by evidence

Compare exact beneficiary references, currency, and integral minor amounts. Distinct positions with a repeated identity establish a source duplicate, and comparison retains all rows without selecting a winning record. Compare outcomes using the existing provider revision rules and treat the lifecycle and financial application independently. An older consistent observation is a capture timing difference. A provider result ahead of comparable local evidence is evidence lag. Equally revised disagreements and incompatible terminal outcomes are evidence conflicts. A matched terminal result without its effect is awaiting local apply. A reversed local payment can still match the original execution. Posted journal, hold, and available balance remain Ledger facts. [Evidence rules](../../../specs/simulated-provider-integration/spec.md) · [Financial authority](../../../../docs/financial-invariants.md)

Key findings by original instance, provider request UUID, and discrepancy type. Store observations by run and append transitions with the evidence identities that authorized them. Compare source capture order independently on the provider and internal sides. A transition requires both inputs to be at least as recent, with a newer input on at least one side and sufficient coverage for the change. Use source-local capture order, assigned with capture, so clock skew and worker completion order do not decide recency. When runs are incomparable or coverage is incomplete, retain observations without regressing the confirmed finding. A previously cleared finding can reopen on a comparable newer discrepancy. A proposed implementation updates the projection and appends its transition together under a row guard or compare-and-set. Replaying a saved run has a stable input identity and cannot repeat a transition.

### Operate through authorized commands and preserve financial boundaries

Expose explicit run and replay, inspect, disposition, and single-item requeue commands through the internal CLI. Use independently granted privileges for those four capabilities. Keep imported content and recovery work protected from direct writes by CLI or reporting roles. Derive audit attribution from the authenticated login, including in guarded SQL functions. Routine output uses identifiers and bounded reasons. Authorized inspection can show necessary evidence details. Export tokens, claim tokens, and raw payloads stay out of routine output.

Maintain a durable revision on the target of an operator decision. A disposition addresses a finding or an identified handoff case. A requeue targets the case for one recovery work item. Bind each command UUID to the authenticated actor, action, target, expected revision, reason, and evidence reference. Authorize before replay lookup. Return a saved exact result before checking the revision and reject conflicting UUID reuse. Store accepted decisions and expected rejections as auditable outcomes. Under a guarded transaction, serialize each new command, lock its case, compare the expected revision, recheck current eligibility, and persist the outcome. Acknowledgment and escalation only record review and preserve the finding's evidence-driven state.

Requeue paused work only with a usable required capability and a trusted basis for acting on the original request. Exhaustion can enter a fresh bounded cycle after the relevant dependency is available. A pin mismatch requires the original pinned instance to be usable again or sufficient verified evidence already committed for local apply. Unexplained evidence conflict remains parked. An operator disposition or a reporting export supplies no authority to alter Payment evidence. Carry a trusted pinned-availability check, when needed, into the guarded path after the HTTP call and revalidate applicable local state. Recheck the committed effect, original pin, stored evidence, case revision, and work state inside PostgreSQL. If a financial effect already exists, record the saved result and avoid another cycle.

For requeue, acquire Payment before recovery work and the linked operator case. Keep command deduplication independent of paths that take financial locks. Commit the queue transition, prior reason and attempt history, new cycle state, case revision, and audit atomically. Retain the existing dispatch and lease guards. A parked reversal can proceed from its recorded confirmation only. Existing Payment and Ledger operations still own financial application, their Account → sorted balances → Payment lock order, the claim fence, and sealed posting checks. The new operator path touches scheduling and audit, and cannot resubmit, repin, initiate reversal, or release a hold from uncertainty. [Recovery ADR](../../../../docs/adr/0020-payment-outcome-recovery.md) · [Settlement and reversal ADR](../../../../docs/adr/0019-payment-settlement-and-reversals.md)

### Verification and decision record

Use a separate simulator JVM over HTTP and real PostgreSQL. Inject loss before and after checkpoint or command commit, snapshot expiry and restart, unstable pages, duplicate rows, cross-window execution, older and incomparable captures, role violations, and competing operator commands. Verify the absence of unauthorized changes to evidence, holds, and sealed journals using independent sessions and balance reconstruction where relevant. Explicitly exercise original pin loss, matching terminal evidence, and recorded reversal requeue.

Propose a new ADR linked from ADRs 0003, 0015, 0018, 0019, and 0020. Record authorization, data retention, replay, and evidence authority. Verify the Mermaid changes against the implemented export, schema, grants, worker handoff, and failure tests. Keep progress and learner evidence independent.

## Risks / Trade-offs

- A simulator restart can end access to an unfinished snapshot. Treat coverage as a gap and retain the partial checkpoint. Completed stored captures remain replayable.
- Capture time and event time answer different questions. Preserve both source capture times and use only trustworthy event timestamps and source-local capture ordering.
- Retained FinOps evidence and audits grow with activity. Bound each run and keep records access-restricted. Automatic deletion is deferred.
- A requeue may still exhaust again. Retain prior history and show the next handoff without changing an unresolved hold.

## Migration Plan

1. Apply a forward migration for reconciliation-owned persistence, guarded operator grants, durable submission timing, and recovery cycle history. Keep financial history and existing holds intact. Preserve uncertain timing and old instance coverage as unknown.
2. Roll out compatible Payment writers and the simulator's authenticated optional export. Provision the export-only credential and the separate CLI grants. Verify existing submission, status, reversal, and V17 recovery paths before granting operator execution.
3. Enable the CLI for authorized operators. Run a bounded verified capture and verify access boundaries and requeue guards before broad use. Operational rollback disables the new CLI privileges and export while retaining committed captures, operator history, and recovery and financial state.
