# agent_orchestration_sample

This orchestrator uses a directed acyclic graph workflow, human-in-the-loop approvals, and automated failure recovery. 
It begins with a user's goal and scenario mode (i.e. Greenfield, Brownfield, Ambiguous), and can optionally gather codebase and Git baseline context (via the ContextLineageService).
It then routes tasks across different models (e.g. for execution or planning) with response caching ( LlmResponseCache).
Policy rules  are enforced via PolicyGuardrailEngine. 
During execution, it coordinates specialized stages: requirements, clarification, architecture design, code generation, test generation, documentation, and validation and 
pauses at set checkpoints (AMBIGUITY_CLARIFICATION, DESIGN_REVIEW, and release approval) for human approval or adjustments.
The recovery controller handles retries, replanning (ARCHITECT), or clean rollbacks (ROLLED_BACK) when a stage fails. 
As a final step it emits release artifacts (i.e. RELEASE_SUMMARY.json).