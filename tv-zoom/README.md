# tv-zoom

A small program for a **rooted LG TV**. The app in this repository uses it to zoom what is on the
screen, change photos at once and switch between photos and videos quickly. Without it the app
works over ordinary DLNA.

## Before you install

- **Tested on one TV only:** LG UM7570PSB (2019), webOS 4.10.2, Realtek chip. It calls private LG
  libraries and writes to the picture memory of LG's photo viewer. On another model or firmware it
  may do nothing, freeze the picture or make the TV restart.
- **No password.** It listens on TCP port 8127, and any device on your network can send it pictures
  and videos of its own to show. Do not install it on a shared or public network, and never forward
  that port to the internet.
- It runs as root and starts with the TV.
- You need a TV rooted with [Homebrew Channel](https://github.com/webosbrew/webos-homebrew-channel)
  and SSH or telnet access.

## Install

Copy `tv-zoom-tv.tar.gz` from the release page to the TV, then on the TV, as root:

```sh
mkdir -p /tmp/tz && tar xzf tv-zoom-tv.tar.gz -C /tmp/tz && sh /tmp/tz/install.sh
```

It prints `installed`. The files go to `/var/lib/webosbrew/foto-zoom`, with a start-up script at
`/var/lib/webosbrew/init.d/S97foto-zoom` and a permission file in `/var/luna-service2-dev`.
The app finds the program by itself. The log is `/tmp/foto-zoom.log`.

## Remove

```sh
sh /var/lib/webosbrew/foto-zoom/uninstall.sh
```

## Limits

- Videos up to 2048x1088 are kept ready behind a photo. 4K videos do not fit in the decoder memory
  next to an open photo, so they open over DLNA, with the first frame shown meanwhile. On the test
  TV, loading a 4K video next to a photo made the TV restart, so the program refuses it.
- Videos recorded with the phone upright cannot be zoomed: the TV loses the rotation.

## Build

`build.sh` tests, builds and packs it on Linux; see the comments in it. The release files are made with
it on GitHub. The commands are described at the
top of `src/main.rs`. `test/` has two small clients that talk to a running program.
