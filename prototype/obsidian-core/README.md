# OBSIDIAN CORE IV prototype (#26, phase B)

Standalone visual prototype, not part of the AdShield APK. Design notes, references, licenses and measurements:
[docs/design/OBSIDIAN_CORE_IV_RESEARCH.md](../../docs/design/OBSIDIAN_CORE_IV_RESEARCH.md).

| Path | Content |
| :--- | :--- |
| `assets/shaders/*` | GLSL ES 3.00 shared by Android and the web preview (scene raymarch, bands, bloom, composite) |
| `assets/timeline.json` | Original multi-track activation timeline, layer Z, band parameters |
| `android/` | GLES 3.0 host (`ProtoActivity`, `CoreRenderer`, `CoreModel`, `CoreCamera`, `MiniJson`), package `com.waydefu.obsidiancore.proto` |
| `web/` | WebGL2 preview with the same model (`core-model.js` mirrors `CoreModel.java`) |
| `test/` | `CoreModelTest` (JVM) and Java/JS frame parity (`ParityDump` + `parity.mjs`) |
| `tools/capture.mjs` | Deterministic Playwright frame capture for recordings and stills |
| `build-prototype.sh` | aapt2 → javac → tests → d8 → zipalign → apksigner (throwaway key) and size report |
