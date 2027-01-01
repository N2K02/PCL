## Experimental
- Added: Optional authenticated Rust Noise encryption over Bluetooth using an explicitly shared pairing key.
- Added: Secure pairing controls and authenticated connection status on Home.
- Improved: Call and contact information is sent only after the peer confirms a compatible protocol.

## Stable
- Improved: Contact synchronization, bounded command scheduling and connection testing between Gateway and Remote.
- Changed: Ring timeout and reconnection safeguards now use bounded native state decisions.
- Improved: Dialpad contact suggestions and local call prediction using the native Rust core.
- Changed: Modern connection dashboard, grouped settings and near-black charcoal dark mode.
- Improved: Shared app updater and verified download handling.
- Improved: Active controls follow Android system Material You colors while dark surfaces stay charcoal.
- Fixed: Dashboard call actions use clear, consistent semantic colors and comfortable touch targets.
- Changed: Call authorization and concurrency use Rust; optional authenticated Bluetooth encryption protects the application link.
