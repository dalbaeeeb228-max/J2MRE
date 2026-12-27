# Third-party components and origins

J2MRE is distributed under GNU GPL version 2 or later (see LICENSE).

## Components taken from MREmu-for-sc6531 (fpmre)
- Source: https://github.com/Hamedhmd05/MREmu-for-sc6531 (folder `fpmre/`)
- Licence: GNU GPL v2 (`fpmre/COPYING`). The repository root LICENSE (Unlicense) applies only to files outside `fpmre/`.
- Behaviour references: MREmu (XimikBoda and contributors, GPL-2.0). The `.vxp` layout, ADS start layout and CREATE/PAINT message order follow MREmu.
- `zinf.c` in fpmre follows zlib's `puff.c` (Mark Adler, zlib licence).

## Not included
- MediaTek MRE SDK files are not part of this repository. They are confidential (see fpmre/THIRD_PARTY.md).
- Commercial `.vxp` applications are not included.

## Changes made in this integration
- Frame presentation cap (`mre/GameCanvas.java`, `PRESENT_MIN_MS = 33`). The idea (limit how often a finished frame is presented, and present a held-back frame on a later tick) comes from fpmre's `mrert.c` (`min_present_ms`). The Java code is written independently; no code was copied.
