# J2MRE 1.0.1

- `J2MRE.jar` and `J2MRE.jad`: CLDC 1.1 (class version 45.3) with preverification frames (StackMap).
- Fixes VerifyError on mre/MreLauncher on devices that require preverified classes.
- Screen layout checked for guest 240x320, 320x240 and 176x208 on devices 128x128 to 640x360.
- Built and verified on the host JVM only. Not yet confirmed on a real phone.
