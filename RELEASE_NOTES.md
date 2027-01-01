## Experimental
- Added: Optional authenticated Rust Noise encryption over Bluetooth using an explicitly shared pairing key.
- Added: Secure pairing controls and authenticated connection status on Home.
- Improved: Call and contact information is sent only after the peer confirms a compatible protocol.
- Added: Local microphone and output tests using the Rust DSP and Opus codec; ordinary call control needs no microphone permission.
- Added: Optional Gateway phone app authorization enables per-call hold, resume, swap, conference and DTMF over secure Bluetooth.

## Stable
- Improved: Contact synchronization, bounded command scheduling and connection testing between Gateway and Remote.
- Changed: Rust ring/reconnection safeguards and local microphone/output diagnostics using the voice codec.
- Improved: Dialpad contact suggestions and local call prediction using the native Rust core.
- Changed: Modern connection dashboard, grouped settings and near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
- Improved: Active controls follow Android system Material You colors while dark surfaces stay charcoal.
- Fixed: Dashboard call actions use clear, consistent semantic colors and comfortable touch targets.
- Changed: Rust call authorization, encrypted Bluetooth and optional per-call advanced Telecom controls.
