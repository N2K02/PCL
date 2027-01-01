## Experimental
- Changed: Call authorization decisions use the native Rust engine when available.
- Changed: Remote call ownership and acknowledgement timing use the same native policy.
- Changed: Call waiting and ambiguous-call safeguards use native state decisions with the existing fallback.

## Stable
- Improved: Contact synchronization and bounded contact-file processing between Gateway and Remote.
- Changed: Ring timeout and reconnection safeguards now use bounded native state decisions.
- Improved: Dialpad contact suggestions and local call prediction using the native Rust core.
- Changed: Modern connection dashboard, grouped settings and near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
- Improved: Active controls follow Android system Material You colors while dark surfaces stay charcoal.
- Fixed: Dashboard call actions use clear, consistent semantic colors and comfortable touch targets.
- Changed: Call authorization, ownership and concurrency decisions use the native Rust policy engine.
