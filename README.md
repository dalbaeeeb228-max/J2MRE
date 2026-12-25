# J2MRE: MRE / VXP emulator for J2ME

J2MRE runs MediaTek MRE (VXP) games on Java ME (CLDC 1.1 / MIDP 2.0) phones and emulators.
This repository contains only the Java source code of the emulator.

## Layout

- `src/vxp/` — the MRE runtime: VXP/RAW and ELF loaders, the ARM CPU emulator, guest memory,
  the MRE API (`KaiMreApi`), graphics, audio (MMAPI), file system and save storage.
- `src/mre/` — the MIDlet UI: game list (Canvas), game screen, settings, key remapping,
  icons, splash screen, error messages and the launcher (`MreLauncher`).
- `tools/build_support/` — helper classes used by the build (load every class, verify loading).
- `tests/` — host-side tests and a helper for inspecting game files on a desktop JVM.

## Requirements

- JDK 8 or newer (for compiling the sources).
- MIDP / CLDC API jars, for example `cldcapi11.jar`, `midpapi20.jar`, `mmapi.jar`.
- ProGuard, optional, for obfuscation of the final JAR.

## Build (outline)

```sh
javac -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath cldcapi11.jar:midpapi20.jar:mmapi.jar \
  -d classes $(find src -name "*.java")
```

Then package the classes into `J2MRE.jar` with a MIDlet manifest, and write `J2MRE.jad`
with the JAR size. Run the emulator in a J2ME emulator (MicroEmulator, WTK) or on a phone.

## Status

- Many VXP/MRE games start and draw; others stop at unimplemented APIs or memory faults.
- Not every MRE API is implemented. Unimplemented calls are reported in the error message.
- Not tested on real hardware for every feature. Treat the emulator as work in progress.

## Notes

- Game files, SDK headers and third-party assets are not part of this repository.
- Payment and SMS billing functions are not implemented to work, and must not be used to bypass purchases.
