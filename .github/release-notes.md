**Files**

- The `.apk` file: the Android app (Android 10 or newer). This is all you need for an ordinary DLNA TV.
- `tv-zoom-tv.tar.gz`: optional helper for a **rooted LG TV**. [How to install and remove it](https://github.com/AlisonQueiroz/dlna-tv-cast/blob/main/tv-zoom/README.md).
- `SHA256SUMS`: checksums.

**Before you install**

- The helper was tested on one TV model only (LG UM7570PSB, webOS 4.10.2). On another it may freeze the picture or restart the TV.
- The helper has no password: any device on your local network can use it.
- Uninstall the original DLNA TV Cast first. The package name is the same, but the signature is different.

Built by GitHub from the code of this tag. To check a file: `gh attestation verify <file> -R AlisonQueiroz/dlna-tv-cast`.
