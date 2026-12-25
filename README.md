# J2MRE

J2MRE is an emulator for MediaTek MRE (VXP) applications that runs on Java ME
(CLDC 1.1 / MIDP 2.0) phones and in Java ME emulators.

## What it emulates

- **Loading:** VXP packages in RAW (compressed) and ELF form, including the resource table.
- **CPU:** an ARM / Thumb processor with guest memory mapped into a flat address space.
- **MRE API:** the `vm_*` functions that applications call. Each function is either implemented,
  answered with a neutral default, or reported as unsupported.
- **Graphics:** layers, canvases, images, fonts, primitives and clipping.
- **Audio:** MIDI, WAV, MP3 and AMR playback through MMAPI, when the phone supports them.
- **Files and storage:** a virtual file system per application and the save store.
- **Interface:** a game list with icons, a game screen with key mapping, scaling and a frame counter,
  settings saved between runs, and friendly error messages.

## Source layout

- `src/vxp/` — the runtime: loaders, CPU, memory, the MRE API, graphics, audio, file system.
- `src/mre/` — the MIDlet user interface: game list, game screen, settings, key mapping, icons.
- `tools/build_support/` — helper classes for checking that the classes load.
- `tests/` — host-side tests that run on a desktop Java virtual machine.

## Limits

- Not every MRE API is implemented. Calls that are not implemented are reported with a message.
- Some applications stop early or fail on memory access. Their status depends on the API coverage.
- Payment and SMS billing features are not implemented and do not perform purchases.
- The emulator has been checked in a desktop environment. Test it on your own device before relying on it.
