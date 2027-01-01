## Experimental
- Fixed: Manual installation is blocked during local or linked calls, including uncertain Telecom state.
- Fixed: Local calls can select an available SIM and answer or decline directly from the incoming notification.
- Fixed: Remote swap and conference confirmation requires actual changed call topology.
- Changed: Live call audio stays disabled pending two-phone verification; the local Rust audio test remains available.
- Improved: Remote cellular audio requires one verified active non-conference call, including all unfiltered Telecom call states.
- Fixed: Call audio consent and active sessions are tied to the exact call snapshot revision; changes revoke consent.
- Improved: Privileged cellular audio authorization is blocked while the phone is locked.

## Stable
- Improved: Contact synchronization, bounded command scheduling and connection testing between Gateway and Remote.
- Changed: Rust ring/reconnection safeguards and local microphone/output diagnostics using the voice codec.
- Improved: Dialpad contact suggestions and local call prediction using the native Rust core.
- Changed: Modern connection dashboard, grouped settings and near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
- Improved: Active controls follow Android system Material You colors while dark surfaces stay charcoal.
- Fixed: Dashboard call actions use clear, consistent semantic colors and comfortable touch targets.
- Changed: Rust call authorization, encrypted Bluetooth and optional per-call advanced Telecom controls.
