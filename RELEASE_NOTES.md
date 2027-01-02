## Experimental
- Improved: Rust echo adaptation calculates only RMS rather than unused peak and clipping counts, with bit-exact meter parity tests.
- Improved: Rust echo prediction skips unused reference power calculations while adaptation is frozen during double-talk.
- Improved: Fixed-size Rust voice jitter queue removes per-packet tree allocation and preserves adaptive playout and packet ordering.
- Improved: Smaller verified Rust update engine and manual-only updater; PCL retains its independent voice, Bluetooth and call-safety features.
- Improved: Rust voice echo processing traverses the ring directly and avoids unused level calculations when no aligned reference is available.
- Improved: Native contact offset parsing stops as soon as its allocated output capacity is exhausted.
- Improved: Advanced call snapshots decode and validate in the Rust wire engine.
- Fixed: Invalid, ambiguous or overflowing call identifiers and duplicate records fail closed.
- Added: Regression tests for canonical snapshots, malformed records and numeric boundaries.

## Stable
- Improved: Contact synchronization, bounded command scheduling and connection testing between Gateway and Remote.
- Changed: Rust ring/reconnection safeguards and local microphone/output diagnostics using the voice codec.
- Improved: Dialpad contact suggestions and local call prediction using the native Rust core.
- Changed: Modern connection dashboard, grouped settings and near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
- Improved: Active controls follow Android system Material You colors while dark surfaces stay charcoal.
- Fixed: Dashboard call actions use clear, consistent semantic colors and comfortable touch targets.
- Changed: Rust call authorization, encrypted Bluetooth and optional per-call advanced Telecom controls.
