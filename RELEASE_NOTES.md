## Experimental
- Improved: Rust echo adaptation calculates bounded PCM16 energy with exact integer accumulation.
- Improved: Voice RMS normalization happens once per frame rather than once per sample.
- Added: Bit-exact regression tests for full-scale samples, partial frames and the larger-input fallback.

## Stable
- Improved: Contact synchronization, bounded command scheduling and connection testing between Gateway and Remote.
- Changed: Rust ring/reconnection safeguards and local microphone/output diagnostics using the voice codec.
- Improved: Dialpad contact suggestions and local call prediction using the native Rust core.
- Changed: Modern connection dashboard, grouped settings and near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
- Improved: Active controls follow Android system Material You colors while dark surfaces stay charcoal.
- Fixed: Dashboard call actions use clear, consistent semantic colors and comfortable touch targets.
- Changed: Rust call authorization, encrypted Bluetooth and optional per-call advanced Telecom controls.
