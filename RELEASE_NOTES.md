## Experimental
- Added: Test connection on Home reports a correlated round trip to the paired phone.
- Improved: Contact sync yields sooner when call commands are waiting.
- Improved: Rust reconnect timing and bounded outgoing command queue.

## Stable
- Improved: Contact synchronization, bounded command scheduling and connection testing between Gateway and Remote.
- Changed: Ring timeout and reconnection safeguards now use bounded native state decisions.
- Improved: Dialpad contact suggestions and local call prediction using the native Rust core.
- Changed: Modern connection dashboard, grouped settings and near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
- Improved: Active controls follow Android system Material You colors while dark surfaces stay charcoal.
- Fixed: Dashboard call actions use clear, consistent semantic colors and comfortable touch targets.
- Changed: Call authorization, ownership and concurrency decisions use the native Rust policy engine.
