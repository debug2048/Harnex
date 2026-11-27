# Runtime host lifecycle

`harnex-host-runtime` provides the native services shared by the CLI and desktop. Node hosts use `bin/lib/runtime-lifecycle.mjs`; the VS Code build bundles that same module rather than maintaining a separate readiness/termination loop. The Node and Rust coordinators follow the same readiness and shutdown contract.

## Ownership contract

- An **owned** connection has an exact child handle and a host lease. Claim the lease before spawning. Withdraw the public manifest before startup or shutdown; do not release the lease until shutdown confirms exit. A failed close retains the child and ownership, reports failure and prevents opening a replacement.
- An **attached** connection may disconnect and release its own client registration. It cannot drain, signal, restart or delete another host's process, manifest or owner lease. SSH service ownership and remote retention remain with the existing remote adapter.
- Host adapters own configuration, credentials, logs, workspace selection, admission, retry/restart policy and public UI state. The common lifecycle layer does not select a workspace or automatically restart a process.

## Readiness

Local readiness requires HTTP 200 from both `/api/v1/scope` and `/actuator/health/readiness`, matching scope/instance response headers, the expected scope/instance/profile/domain in the scope body, and health `status: UP`. PROJECT roots must resolve to the same directory; PERSONAL roots must be null. A listening port or a protocol 401 is insufficient. Probes reject redirects; Rust probes also bypass proxies.

Startup polling has a deadline and checks the exact child and connection generation before and after network I/O. Cancellation, replacement or process exit wins over a successful probe. A response received at or after the deadline cannot publish READY. Authentication and protocol-version handshakes remain adapter responsibilities; personal hosts finish their handshake before returning a usable connection.

## Shutdown

Owned shutdown follows `withdraw manifest → DRAINING → bounded drain → CLOSING → terminate → bounded exit wait → force fallback → confirmed exit → release lease → CLOSED`. Drain and signal failures do not bypass the exit barrier. If the force wait expires, the state is FAILED and ownership stays held. Repeated close calls must be safe. Time budgets remain host policy; the shared code enforces bounded waits, not one universal duration.

Rust local processes use `owned_process::spawn`: a dedicated POSIX process group or a Windows Job Object populated before any child code runs. CLI, desktop and personal Runtime processes use the same shutdown barrier. On Windows it queries and terminates the exact Job, including descendants surviving a root-process crash. Node adapters retain `taskkill /T` on Windows and process groups on POSIX; moving those launches behind a native bridge is a separate migration and must preserve this contract.

Standalone lifecycle regression suites and fixtures are maintained internally. Public source retains build and typecheck entrypoints; platform behavior requires separate validation.
