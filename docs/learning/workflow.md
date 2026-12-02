# Learning workflow

1. Read agent instructions, requirements, architecture, invariants, applicable ADRs, progress, and the current specification. For new changes, use the [OpenSpec workflow](../openspec-workflow.md) and inspect its linked proposal, design, and acceptance scenarios. Inspect the existing code.
2. Preview what the phase teaches and why it matters. Identify Kotlin/JVM, Spring, and financial-domain concepts. Compare the behavior with another backend ecosystem when it explains a practical difference.
3. Present a design with requirements, invariants, alternatives, trade-offs, failure scenarios, and tests. Present critical financial and concurrency decisions before coding. Wait at explicit human approval gates.
4. Implement the requested phase and run applicable checks. Report exact commands, outcomes, and blockers. Preserve phase milestones and expose sensitive operations only after their prerequisites pass.
5. Walk through source, request or worker execution, Kotlin features, Spring runtime behavior, transaction boundaries, and failure paths. Focus on decisions the learner should be able to defend.
6. Assign source edits, failure reproduction, debugging, implementation comparisons, a new test, and an explanation of runtime behavior where relevant. Include expected observations. Leave solutions for the learner.
7. Give five to ten interview questions covering concepts, code, runtime, failures, and design trade-offs. During an interactive check, ask one question at a time. Evaluate the answer, offer progressive hints, and explain gaps after an attempt.
8. Update progress and create a learning note for the phase with objectives, concepts, source references, runtime behavior, decisions, exercises, interview questions, further reading, and known gaps.

Implementation completion requires acceptance criteria, applicable verification, accurate docs, and recorded limitations. Learning completion requires the learner to demonstrate understanding through exercises or a knowledge check. Record evidence separately.

After each major phase, support an independent review covering Kotlin idioms, Spring, finances, transactions, concurrency, failure handling, security, boundaries, testing, and maintainability. Record severity and source references.
