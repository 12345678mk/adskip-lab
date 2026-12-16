# adskip-lab

Verification CI for pinned GKD upstream plus a seven-file candidate-learning domain/test overlay. Upstream: https://github.com/gkd-kit/gkd commit 301e7e0a2aeb6ede954dcb93dbf53e56ae45a57d (GPL-3.0). The overlay is distributed under GPL-3.0-only; upstream license text is available at https://github.com/gkd-kit/gkd/blob/301e7e0a2aeb6ede954dcb93dbf53e56ae45a57d/LICENSE .

The workflow records overlay hashes and runs JVM compilation and learning tests before attempting the debug APK. It does not yet implement UI wiring, production approval/activation, real AI provider calls, or hosts integration. This is not a complete standalone product. Builds never install an APK on a device. A failed run is not evidence of a working feature.
