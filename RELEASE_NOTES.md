## Experimental
- Changed: Incoming contact synchronization length and session decisions use native Rust.
- Changed: Remote ring timeout and heartbeat safeguards use a bounded native state machine.
- Changed: Reconnection safeguards keep unfinished calls suppressed after disconnect.

## Stable
- Improved: Contact synchronization and bounded contact-file processing between Gateway and Remote.
- Changed: Ring timeout and reconnection safeguards now use bounded native state decisions.
- Improved: Dialpad contact suggestions and local call prediction using the native Rust core.
- Changed: Modern connection dashboard, grouped settings and near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
