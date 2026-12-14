# Printer Module Provenance

- Source repository: https://github.com/m0931640881-png/orangepos-v1
- Read-only checkout: `/tmp/orangepos-v1-readonly`
- Source HEAD verified before transfer: `42d9c8b301c410cf253c706d06229400d6a20e43`
- Source module: `modules/orangepos-printer`
- Destination: `/home/ubuntu/orangepos/modules/orangepos-printer`
- Transfer rule: source module files were copied without editing the module implementation; app-facing wrappers and integration live outside the copied module.
- Source review confirmed Bluetooth Classic SPP, raw TCP, USB printer transport, Big5/Traditional Chinese support, and the 350 ms spacing/cut behavior in source code. This source review is not a physical-hardware compatibility test.
- The copied Expo module is registered from the helper project through a local `file:modules/orangepos-printer` dependency and the helper's config plugin. The main POS repository is read-only and was not edited or pushed.
