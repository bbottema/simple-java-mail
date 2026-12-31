# Authenticated SOCKS socket ownership

Authenticated SOCKS uses the optional client module through Angus's independent transport-socket hook. The client logs in and opens the remote SMTP tunnel before Angus starts SMTP or TLS. There is no local listener, anonymous relay connection, setup executor or forwarding thread. [ADR 0043](../adr/0043-direct-authenticated-socks-sockets.md) owns this architecture; [ADR 0010](../adr/0010-authenticated-socks-bridge.md) preserves the former bridge design as history.

## Actors and ownership

| Actor | Responsibility |
| --- | --- |
| Angus transport factory decorator | Retain the selected application factory, create an unconnected plain socket and capture its physical handle before proxy setup. |
| `SocksSocket` | Wrap that physical socket, retain per-connection proxy credentials, authenticate and issue CONNECT using one cumulative connection budget. |
| Angus transport | Apply native read/write timeout handling, TLS and SMTP to the resulting destination socket. |
| Managed send | Retain the physical socket before wrapping so a supported abort can reach it during setup. |
| Dedicated probe | Give the fresh facade access to the inspection's stop record and track it only after successful wrapping. |
| Pool lease or retained scope | Keep the physical transport alive until release or disposal, using the existing registration and lease fences. |

Authenticated destinations keep foreground-only acquisition. Building a Mailer, inspecting choices or constructing a socket provider does not resolve names, connect, invoke application socket factories or start networking workers. Healthy pooled transports remain reusable. Removing the bridge does not enable background authenticated connection creation.

## Setup and closure

A [probe](02-mailer-lifecycle.md#closing-while-a-connection-check-is-running) borrows the same
interruption record through `AuthenticatedSocksSocketProvider.ProbeControl`. Check before the
physical connection and each new request. An application socket can clear the thread flag on the
very next call, even between two reads of a single reply. Observe on both sides of those calls
and before failure cleanup. A request already written can finish flushing and receiving its reply.
A stop during login still prevents CONNECT. A stop during CONNECT can arrive after the remote
socket opened. Keep genuine refusals and close through the facade. No probe callback runs inside
the state monitor.

```mermaid
sequenceDiagram
    participant Angus as Angus connect worker
    participant Factory as Transport factory
    participant Owner as Send or probe
    participant Socket as SOCKS socket
    participant Proxy as Remote SOCKS proxy
    Angus->>Factory: Create a plain unconnected socket
    opt Ordinary send
        Factory->>Owner: Track the physical socket for cancellation
    end
    Factory->>Socket: Wrap the physical socket
    opt Dedicated probe
        Factory->>Owner: Track the facade with this probe's stop record
    end
    Factory-->>Angus: Return the facade
    Angus->>Socket: Connect
    Socket->>Proxy: Open TCP and select a method
    opt Proxy requires login
        Socket->>Proxy: Authenticate
        Proxy-->>Socket: Login reply
    end
    alt Probe stopped before CONNECT
        Socket->>Socket: Close the owned socket
        Socket-->>Angus: Stop setup
    else Still eligible
        Socket->>Proxy: CONNECT
        Proxy-->>Socket: Tunnel reply
        Socket-->>Angus: Restore read timeout and return
        Angus->>Angus: Continue with TLS and SMTP as configured
    end
    Note over Socket,Proxy: One remaining setup budget across all requests
```

The socket facade's state monitor protects connection admission, destination publication and
the closed flag. One caller marks the facade closed before releasing the monitor. A late
handshake can no longer publish a usable destination. Status checks and physical close run
outside the monitor, so a blocked socket callback cannot keep another caller from observing closure.

An ordinary send can already have closed the underlying socket during cancellation. Skip
physical close only when the socket confirms this. If the status check throws, make one
close attempt anyway. Keep the setup failure first, if present, with the status failure and
any subsequent close failure available through the suppressed exceptions. The facade stays
closed even if the physical socket failed to close.

For diagnostics the facade reports a failed status check and a failed close separately,
before a surrounding setup exception can hide either one. A socket can throw before or
after releasing its resources. Report that uncertainty, preserve a genuine refusal and
keep the observation with this inspection only. A successful retry still identifies an
earlier cleanup problem in its warnings.

The destination remains the original SMTP endpoint, including its address family or unresolved name. The physical connection goes to the configured proxy. Socket binding, options and passive endpoint inspection preserve that distinction. TLS stays with Angus, retaining the original SMTP hostname, SNI, client certificates and trust policy.

Zero connect timeout remains unlimited. A finite timeout is not restarted for authentication or CONNECT. Setup restores the ordinary read timeout before TLS and SMTP. No separate proxy read, idle or write timer is introduced.

## Failure isolation and supported abort

A complete RFC 1929 rejection carries typed authentication evidence from that connection. The invoking failover policy applies to fresh and cached facts; its authentication permission is disabled by default. A malformed reply remains an unknown failure, and certificate permission is independent. Concurrent sockets do not share credentials, probe state, failure facts or abort ownership.

For the supported managed route, stop closes the captured upstream socket without waiting for the SMTP monitor or a relay reader. Publication after stop still closes the late handle. The existing exclusive-lease fence prevents a retired callback from touching the next borrower. See [transport abort](07-angus-transport-abort.md#direct-authenticated-socks) and [pool claims](06-pool-claims-and-leases.md).

Supplied Sessions and opaque factories retain their existing physical-abort and total-deadline limits. Authenticated connectivity alone grants neither capability. An unsupported provider is rejected before network effects; the connection cannot fall back to anonymous proxying. Local socket disposal, the remote peer's later EOF observation and SMTP acceptance remain different events.

## Source and regression anchors

- [SocksSocket](../../modules/authenticated-socks-module/src/main/java/org/simplejavamail/internal/authenticatedsockssupport/socks5client/SocksSocket.java): passive provider construction, setup budget, state monitor and physical ownership.
- [Socks socket controls](../../modules/authenticated-socks-module/src/test/java/org/simplejavamail/internal/authenticatedsockssupport/socks5client/SocksSocketProviderTest.java): endpoint/options, protocol boundaries and cleanup.
- [Direct routing](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/AuthenticatedSocksDirectRoutingTest.java), [pending setup](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/AuthenticatedSocksPendingSetupTest.java) and [established abort](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/AuthenticatedSocksEstablishedAbortTest.java): real provider-path ownership and cancellation boundaries.
- [Authentication failover](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/SocksProxyAuthenticationFailoverTest.java): explicit permissions, cached failures and concurrent route isolation.
- [Unsupported provider](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/AuthenticatedSocksUnsupportedProviderTest.java): useful rejection before transport/factory/network effects or Session mutation.

These controls describe specific contracts and interleavings. They do not promise bounded completion for arbitrary native DNS, application callbacks or opaque custom socket code.

## Capacity inspection

A [pool availability signal](06-pool-claims-and-leases.md#before-a-claim) can refer to an unused allocation slot. It does not construct an authenticated socket, negotiate a tunnel or change the foreground-only rule. Only the eventual physical setup can supply an abortable socket.
