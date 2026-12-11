# SMTP connection failover

This folder contains maintained implementation documentation for coordinated SMTP connection failover in the unreleased 10.0.0 development line. It explains the architecture and the contracts to preserve as the code evolves.

Start with the [architecture guide](architecture.md) for the onion responsibility map, Mermaid UML, abstraction lifetimes, destination ownership, routing, recovery and transport cleanup. Use the concurrency page for monitor boundaries and interleavings; the ADR records the design rationale.

| Question | Documentation |
| --- | --- |
| Where does failover fit, and which abstractions own it? | [Implementation architecture](architecture.md) |
| Which seams deserve deeper review in the current implementation? | [Prioritized ownership and handoff seams](architecture.md#11-deeper-implementation-review-seams) |
| When can a second Mailer use a caller-supplied Session? | [Session ownership before registration](../concurrency/06-pool-claims-and-leases.md#session-ownership-before-registration) |
| Who may recheck a failed destination, and which observations remain valid? | [Connection failover and recovery state machines](../concurrency/10-connection-failover.md) |
| Which APIs and ownership rules were chosen? | [ADR 0029](../adr/0029-smtp-submission-failover.md) |
| How do I configure Java, properties, Spring or CLI failover? | [User guide source](../../simplejavamail.org/src/pages/smtp-connection-failover.hbs) |
| Where are the feature and related work tracked? | [#755](https://github.com/bbottema/simple-java-mail/issues/755), the clustered-ownership correction [#757](https://github.com/bbottema/simple-java-mail/issues/757), and [published pool integration boundaries](architecture.md#6-pool-and-provider-integration-boundaries) |
| Which checks protect the implementation? | [Regression map and verification commands](architecture.md#10-regression-evidence-and-maintenance-verification) |
| How do public tests protect refactoring without depending on engine internals? | [Public-boundary tests](architecture.md#public-boundary-tests) |
| Which explicit states own recovery and resource handoff? | [State-machine guide](../concurrency/10-connection-failover.md) |
| What options informed the design? | [Failover architecture decision](../adr/0029-smtp-submission-failover.md) |
| How do I maintain or optimize the shared onion image? | [Infographic source and publication paths](../concurrency/inside-a-mail-send.md) |

The central contract is connection-only routing before submission. The initiating Mailer owns execution, deadline, cancellation and observation; the selected Mailer owns destination-specific preparation and connection settings. Physical setup evidence may permit another destination under policy. Busy pools, sending-limit waits, local preparation errors and provider invocation do not authorize replay.

When changing routing, preparation, recovery or cleanup:

1. Update the architecture guide and the affected concurrency contracts together with the implementation.
2. Run the relevant regressions listed in the [architecture guide](architecture.md#10-regression-evidence-and-maintenance-verification), including wire tests when provider setup evidence changes.
3. Reconcile and render the Mermaid diagrams, then review the [shared infographic wording and artwork](../concurrency/inside-a-mail-send.md#phase-completion-check).
4. Verify compatible published pool dependencies and the exact candidate's runtime results before release. Architecture documentation alone does not establish a successful run or release publication.
