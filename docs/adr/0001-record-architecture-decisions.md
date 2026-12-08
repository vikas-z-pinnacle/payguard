# ADR-0001: Record architecture decisions

- **Status:** Accepted
- **Date:** 2026-12-04

## Context
PayGuard will be reviewed by an architecture board, and many decisions trade one requirement against another (latency vs durability, simplicity vs scale). Reviewers and future engineers need to see *why* the system looks the way it does, including what we gave up.

## Decision
Every significant decision gets an ADR in `docs/adr/`, numbered sequentially, using this structure:

1. **Status**: Proposed, Accepted, Superseded by ADR-NNNN, or Deprecated.
2. **Context**: the forces at play, with numbers where possible.
3. **Options considered**: at least two, with pros and cons.
4. **Decision**: what we chose, stated plainly.
5. **Consequences**: positive, negative, and explicitly **what we gave up**.
6. **Revisit when**: the measurable signal that would make us reconsider.

ADRs are immutable once accepted. A change of mind is a new ADR that supersedes the old one.

"Significant" means: it is expensive to reverse, it crosses service boundaries, or it changes a guarantee (consistency, durability, security, latency).

## Consequences
- Positive: decisions are reviewable and the reasoning outlives the people who made it.
- Negative: writing ADRs takes time. We accept that for decisions meeting the bar above and skip it for local, reversible choices.
