# Inside a mail send — shared infographic

This is the maintenance source for the [architecture infographic](assets/inside-a-mail-send.png). Keep its wording and the approved artwork together so updating it does not depend on finding the original image-generation conversation.

## Scope

- Version shown: Simple Java Mail 10.0.0 development line.
- Path shown: a pooled asynchronous send with configured connection failover and managed Angus transport.
- Not a release-status graphic, a lock-order graph, or an exhaustive map of every send path.
- Proposed changes stay out of the picture until implemented. Do not add them ahead of the code.

The outer layers group responsibilities rather than literal object containment. The reporting bracket spans the send attempt; observation does not start only after the socket finishes. Synchronous sends, simple batches, open connections, custom mailers, and caller-owned Sessions have their own paths and contracts in the catalogue and user documentation.

## One master, optimized website derivative

| Surface | Source or consumer |
| --- | --- |
| Canonical artwork | [`assets/inside-a-mail-send.png`](assets/inside-a-mail-send.png) in this repository |
| Editable wording and update brief | This Markdown file |
| Concurrency catalogue | [Overview in the index](README.md#start-with-the-overview), using the local master |
| Website asset | `simplejavamail.org/src/assets/architecture/inside-a-mail-send.png`, a web-optimized derivative of the master |
| Website component | `simplejavamail.org/src/_includes/components/mail-send-architecture.hbs`, shared by any page that embeds it |
| Website entry point | `sending-and-execution.html#section-send-architecture`; diagnostics and result guidance link there |
| Umbrella issue | [#722](https://github.com/bbottema/simple-java-mail/issues/722), embedding the master through the development branch's raw-file URL |

Keep artwork and wording changes in the canonical master and derive the website asset from it. The website PNG may use a reduced palette or different compression while preserving the dimensions, labels, connections and readable lettering. Its bytes and hash may therefore differ from the master. The current website derivative is an indexed-color PNG; the master retains its RGB encoding.

The issue's branch URL follows the canonical asset; do not upload a competing permanent issue attachment. Use the SHA-256 prefix of the asset served on each surface for its `v` query value. The issue embed follows the master hash; the website component follows the optimized website hash. Update the website query after an encoding-only optimization too.

| Current asset | SHA-256 revision prefix | File size |
| --- | --- | --- |
| Canonical master / issue embed source | `3e51924c4e9c` | 2,050,207 bytes |
| Optimized website source / component | `64c285f68384` | 366,973 bytes |

Both images are 1536 × 1024. The [archived image-edit prompt](https://github.com/bbottema/simple-java-mail/blob/9f094c845b5bf403ce74ccd24036d21fa7cf532b/output/imagegen/inside-a-mail-send-failover-prompt.txt) records the exact requested wording and preserved layout. The generated working files were subsequently removed; the immutable history link retains this reference.

## Text and layout source

Preserve the five-layer cutaway onion, numbered callouts, readable class names, and the separate connected reporting band. Update the relevant callouts in place instead of redesigning the whole image. No slogans, handwritten asides, scope glossary, batch footnotes, or disconnected completion diagram.

Title: **Inside a mail send**

Subtitle: **Simple Java Mail 10.0.0 · layers, responsibilities and control**

Path caption: **Illustrated path: pooled async send with configured connection failover**

| Layer | Label | Role text |
| --- | --- | --- |
| 01 — Entry & supervision | `MailerImpl` | Admits work; async preparation runs on the executor. |
| 01 — Entry & supervision | `MailSendOperations` | Tracks active calls and coordinates shutdown. |
| 02 — Execution & control | `MailSendExecutor` | Admission, queue and send workers. |
| 02 — Execution & control | `MailSendOperation` | One call: start, stop and result completion. |
| 02 — Execution & control | `MailSendControl` | Deadline budget and registered stop actions. |
| 03 — Per-email send & routing | `MailConnectionRoute · ConnectionRecovery` | Fail over before submission; coordinate failure rechecks. |
| 03 — Per-email send & routing | `SendMailClosure · TransportRunner` | Submit once through the selected Mailer. |
| 03 — Per-email send & routing | `AcquiredMailTransport` | Owns transport cleanup and pooled lease release. |
| 04 — Connection pool | `BatchTransportEngine · transport lease` | Select candidates; acquire, release or invalidate. |
| 05 — SMTP & network | `AngusMailTransportAdapter` | Captures provider-specific send facts. |
| 05 — SMTP & network | `ManagedAngusTransport` | Tracks SMTP setup, commit and socket abort. |

Routing chooses a destination before that destination's message preparation and connection acquisition. All visits remain inside the initiating operation, under its executor, deadline and cancellation control. `ConnectionRecovery` shares availability observations and coordinates operation-led rechecks; it does not add a health executor. The picture's failover path requires configuration, and local preparation errors or submission failures do not authorize routing that email again. For synchronous sends, preparation runs during the caller's operation execution; async execution follows the configured executor, including its direct or caller-runs behavior.

The core is labeled **Socket**. The dashed control route is labeled **Cancellation / deadline signals**, with **Stop requested ≠ work finished** alongside it. It represents stop/abort signals, not Java thread interruption or proof that SMTP did not accept the message.

The separate **Outcome reporting** band starts with:

> Follows each email through the layers above, then reports how the attempt ended.

Its three connected stages read:

| Stage | Role text |
| --- | --- |
| `MailSendAttempt` | Collects Message-ID, timings, connection history and outcome. |
| `MailSendObserverNotifier` | Passes the outcome to your observer. |
| Your application | Receives the callback inline or on your configured executor. |

Never turn SMTP acceptance into an inbox-delivery claim. Keep the reporting bracket connected to all layers, not just the SMTP socket. Check the generated lettering as well as the architecture before accepting a revision.

## Phase completion check

Review this overview whenever a change affects the responsibilities shown and again before release. Compare it with the current code. Use file hashes to check that each publication surface references the intended copy.

1. Compare the class names and responsibilities above with the implementation and relevant [state-machine pages](README.md#start-with-the-question-you-have). Check new connections as well as renamed or removed classes.
2. Decide whether the high-level picture changed. A new capability can fit inside an existing layer without needing another box. Explain your decision in the change review.
3. If changed, update this wording source and edit the canonical PNG together. Keep planned behavior out of the image and preserve the simpler reporting layout.
4. Derive and web-optimize the approved PNG into the website asset path, preserving the artwork and readable lettering. Update the website component's revision query from the website file's hash. Reuse the component wherever the website needs the image.
5. Check the catalogue's relative image link, the website's inline and full-size views, and the image in #722. On an artwork change, update #722's existing embed and its revision query rather than adding another competing diagram comment. Do not claim publication until the relevant repository changes have actually been pushed.
6. Before release, use the artwork for the implementation being published. Preserve each versioned release document's own diagram.

After replacing either asset, this check from the root reports its own revision and verifies that all three website component URLs follow the optimized website file:

```powershell
$masterRevision = (Get-FileHash docs/concurrency/assets/inside-a-mail-send.png -Algorithm SHA256).Hash.Substring(0, 12).ToLowerInvariant()
$websiteRevision = (Get-FileHash simplejavamail.org/src/assets/architecture/inside-a-mail-send.png -Algorithm SHA256).Hash.Substring(0, 12).ToLowerInvariant()
Write-Output "Master revision: $masterRevision"
Write-Output "Website revision: $websiteRevision"
$component = Get-Content -Raw simplejavamail.org/src/_includes/components/mail-send-architecture.hbs
$websiteUrl = "inside-a-mail-send.png?v=$websiteRevision"
if ([regex]::Matches($component, [regex]::Escape($websiteUrl)).Count -ne 3) {
    throw 'The website component does not use the optimized image revision everywhere.'
}
```

Compare dimensions and visually check the optimized lettering and diagram against the master. Hash equality is not required between the master and derivative; the generated website image must match the optimized website source. Run the website check/build and internal-link verification. Those check publication mechanics, not the truth of a concurrency claim.

## Detailed contracts

Use the concurrency guides for the mechanics within the five responsibility rings.

- [Relay key verification](07-angus-transport-abort.md#checking-the-relay-key) runs during physical TLS setup.
  The existing connection and provider rings already show its owners and lifetime. It adds no queue, lease or worker.
- Ordinary sends wait for allowance before acquiring a connection. A retained scope already owns its connection during per-email waits. [Sending limits](09-sending-limits.md)
- A local MIME or envelope mismatch produces a preparation failure without a receipt. Reused confidential source material is checked at the final output boundary, where outer encryption can protect it. [Provider entry](01-send-operation.md#local-preparation-and-provider-entry) · [Confidential content at final output](../adr/0008-minimal-mime-structures-and-protection-order.md#confidential-content-at-final-output-accepted-10-november-2026)
- Retry coordination owns pending work in the execution layer. A previous refusal receipt stays with the attempt until another provider invocation begins. [Retry ownership and receipt propagation](11-mail-send-retries.md#intermediate-versus-terminal-failure)
- The telemetry SDK belongs to the application. Its context scopes follow execution turns and retire before work leaves the turn. [Telemetry ownership](13-mail-send-telemetry.md#context-boundaries)
- Managed authenticated SOCKS setup claims the physical socket within the existing connection and provider layers. [Socket ownership](14-authenticated-socks-bridge.md)

### Capacity and dispatch

The [capacity listener](15-capacity-listeners.md) invites application work before the send enters the picture. Admission and reserved places stay in layer 02. Choosing a pool with room stays in layer 04. The [individual outcome](01-send-operation.md) is another view of the existing terminal decision. The five-layer overview retains the same workers, leases and reporting responsibilities.

The shared listener watch and its callback workers can inspect a route before any email exists. A waiting caller can reclaim an expired place within admission. Neither operation acquires a transport or adds a send layer. The [execution hierarchy](README.md#execution-hierarchy) follows one operation through the existing rings. The [resource ownership graph](README.md#resource-ownership-graph) shows where several operations meet, and the [handoff diagram](README.md#capacity-and-execution-handoffs) follows listener requests.

The [failed-check wait](15-capacity-listeners.md#what-can-wake-a-handler) belongs to that listener. [Worker-start recovery](03-executor-admission.md#when-a-worker-cannot-start) stays inside execution and control. Both use the existing resource layers. The diagram still shows one terminal result per reached email.
