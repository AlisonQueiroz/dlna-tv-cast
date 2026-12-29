//! Picture memory of LG's viewer. While it has a photo open it holds two areas, each with room for
//! two pictures of the panel, and uses one of the four places. The phone fills the others in advance
//! and switching between them takes a millisecond.
//!
//! The memory only belongs to the viewer while its program maps it, so that is checked before
//! every write and every switch.
use std::ffi::{c_int, c_void, CString};
use std::io::{BufRead, BufReader, Write};
use std::net::IpAddr;
use std::process::{Child, Command, Stdio};

/// 3840x2160 pixels of Y, Cb, Cr with 8 bits each, full range as in JPEG.
pub const PICTURE: usize = 3840 * 2160 * 3;
pub const COUNT: usize = 4;
const AREA: u64 = 0x3800000;
const STEP: usize = 512 << 10;
const SAMPLES: usize = 256;
const MEMORY: &str = "/dev/rtkmem";
const OWNER: &str = "/usr/sbin/photorenderer";

/// Physical addresses of the two areas in the text of /proc/PID/maps, None unless exactly two.
fn areas(maps: &str) -> Option<[u64; 2]> {
    let mut found: Vec<u64> = maps.lines().filter(|l| l.ends_with(MEMORY)).filter_map(|l| {
        let mut w = l.split_whitespace();
        let (from, to) = w.next()?.split_once('-')?;
        let size = u64::from_str_radix(to, 16).ok()? - u64::from_str_radix(from, 16).ok()?;
        let at = u64::from_str_radix(w.nth(1)?, 16).ok()?;
        (size == AREA && at != 0).then_some(at)
    }).collect();
    found.sort();
    found.dedup();
    (found.len() == 2 && found[1] - found[0] >= AREA - 4096).then(|| [found[0], found[1]])
}

fn place(areas: [u64; 2], slot: usize) -> u64 { areas[slot / 2] + (slot % 2 * PICTURE) as u64 }

/// Where a picture is sampled, to notice when someone else has written over it.
fn samples() -> impl Iterator<Item = usize> { (0..SAMPLES).map(|i| i * (PICTURE / SAMPLES) + i * 3 % 997) }

/// LG draws at the start of either area.
fn used_by_lg(slot: usize) -> bool { slot % 2 == 0 }

/// Part of the picture memory, visible until dropped.
struct View { map: *mut c_void, length: usize, at: *mut u8 }

impl View {
    fn open(start: u64, bytes: usize) -> Result<View, String> {
        let name = CString::new(MEMORY).unwrap();
        let skip = (start & 4095) as usize;
        let length = skip + bytes;
        unsafe {
            let file = libc::open(name.as_ptr(), libc::O_RDWR | libc::O_SYNC | libc::O_CLOEXEC);
            if file < 0 { return Err("no picture memory".into()) }
            let map = libc::mmap64(std::ptr::null_mut(), length, libc::PROT_READ | libc::PROT_WRITE, libc::MAP_SHARED, file, (start - skip as u64) as i64);
            libc::close(file);
            if map == libc::MAP_FAILED { return Err("picture memory refused".into()) }
            Ok(View { map, length, at: (map as *mut u8).add(skip) })
        }
    }
}
impl Drop for View { fn drop(&mut self) { unsafe { libc::munmap(self.map, self.length); } } }

#[derive(Default)]
pub struct Slots {
    /// Viewer the pictures were loaded for.
    viewer: String,
    /// Phone that loads them.
    owner: Option<IpAddr>,
    pid: u32,
    areas: [u64; 2],
    /// Bytes received so far; the picture is complete at PICTURE.
    filled: [usize; COUNT],
    marks: [Vec<u8>; COUNT],
    /// None while LG's own picture is on screen.
    pub shown: Option<usize>,
    switch: Option<Switch>,
}

impl Slots {
    /// Forgets everything: LG's viewer has drawn a picture of its own.
    pub fn reset(&mut self) { *self = Slots { switch: self.switch.take(), owner: self.owner, ..Slots::default() } }

    /// From now on `owner` loads the pictures.
    pub fn take(&mut self, owner: IpAddr) { self.reset(); self.owner = Some(owner) }

    pub fn owned_by(&self, phone: IpAddr) -> bool { self.owner == Some(phone) }

    /// Whether LG's viewer still has the memory.
    pub fn mapped(&self) -> bool {
        self.pid != 0 && std::fs::read_to_string(format!("/proc/{}/maps", self.pid)).ok().and_then(|m| areas(&m)) == Some(self.areas)
    }

    /// `viewer` is the id of the photo on screen.
    pub fn attach(&mut self, viewer: &str) -> Result<(), String> {
        if self.viewer == viewer && self.mapped() { return Ok(()) }
        self.reset();
        let pid = std::fs::read_dir("/proc").into_iter().flatten().flatten()
            .filter_map(|e| e.file_name().to_str()?.parse::<u32>().ok())
            .find(|p| std::fs::read_link(format!("/proc/{p}/exe")).map_or(false, |e| e == std::path::Path::new(OWNER)))
            .ok_or("viewer is not running")?;
        let maps = std::fs::read_to_string(format!("/proc/{pid}/maps")).map_err(|e| e.to_string())?;
        self.areas = areas(&maps).ok_or("unknown picture memory")?;
        self.pid = pid;
        self.viewer = viewer.into();
        Ok(())
    }

    /// Writes the next part of a picture. A picture starts at offset 0 and its parts come in order.
    pub fn load(&mut self, viewer: Option<&str>, slot: usize, offset: usize, bytes: &[u8]) -> Result<(), String> {
        if offset == 0 { self.attach(viewer.ok_or("no photo on screen")?)? }
        if self.shown == Some(slot) || self.shown.is_none() && used_by_lg(slot) { return Err("in use".into()) }
        if offset != 0 && self.filled[slot] != offset { return Err("out of order".into()) }
        self.filled[slot] = 0;
        let view = View::open(place(self.areas, slot) + offset as u64, bytes.len())?;
        for (i, part) in bytes.chunks(STEP).enumerate() {
            if !self.mapped() { self.reset(); return Err("viewer closed".into()) }
            unsafe { std::ptr::copy_nonoverlapping(part.as_ptr(), view.at.add(i * STEP), part.len()) }
        }
        if offset == 0 { self.marks[slot].clear() }
        self.marks[slot].extend(samples().filter(|s| (offset..offset + bytes.len()).contains(s)).map(|s| bytes[s - offset]));
        self.filled[slot] = offset + bytes.len();
        Ok(())
    }

    /// Whether the picture is still there: LG's viewer may have drawn or closed for a while meanwhile.
    pub fn ready(&self, viewer: &str, slot: usize) -> bool {
        self.viewer == viewer && self.filled[slot] == PICTURE && self.mapped()
            && View::open(place(self.areas, slot), PICTURE).map_or(false, |v| samples().zip(&self.marks[slot]).all(|(s, m)| unsafe { v.at.add(s).read_volatile() } == *m))
    }

    /// Does the slow part of `show` in advance.
    pub fn prepare(&mut self) -> Result<(), String> {
        if self.switch.as_mut().map_or(false, |s| s.ended()) { self.switch = None }
        if self.switch.is_none() { self.switch = Some(Switch::start().map_err(|e| e.to_string())?) }
        Ok(())
    }

    pub fn show(&mut self, slot: usize) -> Result<(), String> {
        let at = place(self.areas, slot);
        // A new helper process when the last one is gone.
        for _ in 0..2 {
            self.prepare()?;
            if !self.mapped() { self.reset(); return Err("viewer closed".into()) }
            match self.switch.as_mut().unwrap().to(at) {
                Answer::Done => { self.shown = Some(slot); return Ok(()) }
                Answer::Refused => return Err("switch refused".into()),
                Answer::Gone => self.switch = None,
                Answer::Silent => { self.switch = None; break }
            }
        }
        Err("switch failed".into())
    }
}

/// LG's library runs in a process of its own: if it hangs or crashes, zoom goes on working.
enum Answer { Done, Refused, Gone, Silent }

struct Switch { child: Option<Child>, answers: BufReader<std::process::ChildStdout> }

impl Switch {
    fn start() -> std::io::Result<Switch> {
        let mut child = Command::new(std::env::current_exe()?).arg("switch").stdin(Stdio::piped()).stdout(Stdio::piped()).spawn()?;
        let answers = BufReader::new(child.stdout.take().unwrap());
        let mut new = Switch { child: Some(child), answers };
        // It says so when LG's library is loaded, which is the slow part.
        match new.answer() { Answer::Done => Ok(new), _ => Err(std::io::Error::other("LG's library does not start")) }
    }

    fn ended(&mut self) -> bool { self.child.as_mut().map_or(true, |c| !matches!(c.try_wait(), Ok(None))) }

    fn answer(&mut self) -> Answer {
        if !readable(std::os::fd::AsRawFd::as_raw_fd(self.answers.get_ref()), 2000) { return Answer::Silent }
        let mut line = String::new();
        match self.answers.read_line(&mut line) { Ok(n) if n > 0 => if line == "ok\n" { Answer::Done } else { Answer::Refused }, _ => Answer::Gone }
    }

    fn to(&mut self, at: u64) -> Answer {
        let sent = self.child.as_mut().and_then(|c| c.stdin.as_mut()).map_or(false, |i| writeln!(i, "{at}").is_ok());
        if sent { self.answer() } else { Answer::Gone }
    }
}

impl Drop for Switch {
    fn drop(&mut self) {
        let Some(mut child) = self.child.take() else { return };
        let _ = child.kill();
        // Not here: a process stuck in the driver ends late or never.
        let _ = std::thread::Builder::new().stack_size(64 << 10).spawn(move || child.wait());
    }
}

fn readable(file: c_int, wait: c_int) -> bool {
    let mut p = libc::pollfd { fd: file, events: libc::POLLIN, revents: 0 };
    unsafe { libc::poll(&mut p, 1, wait) > 0 }
}

/// Body of that process: an address per line on stdin. Ends with its parent or after a minute of rest.
pub fn switch_loop() {
    unsafe {
        // What LG's library prints must not mix with the answers.
        let answers = libc::dup(1);
        libc::dup2(2, 1);
        let name = CString::new("libkadaptor.so.1").unwrap();
        let lib = libc::dlopen(name.as_ptr(), libc::RTLD_NOW | libc::RTLD_GLOBAL);
        let find = |n: &str| { let n = CString::new(n).unwrap(); if lib.is_null() { std::ptr::null_mut() } else { libc::dlsym(lib, n.as_ptr()) } };
        let (init, display) = (find("rhal_rpcdev_init"), find("KADP_VO_DisplayPicture"));
        if init.is_null() || display.is_null() { libc::_exit(1) }
        let init: unsafe extern "C" fn() -> c_int = std::mem::transmute(init);
        let display: unsafe extern "C" fn(*const u32) -> c_int = std::mem::transmute(display);
        if init() != 0 { libc::_exit(1) }
        if libc::write(answers, b"ok\n".as_ptr() as *const c_void, 3) != 3 { libc::_exit(1) }
        let mut line = Vec::new();
        while readable(0, 60_000) {
            let mut c = 0u8;
            if libc::read(0, &mut c as *mut u8 as *mut c_void, 1) != 1 { break }
            if c != b'\n' { line.push(c); continue }
            let Some(at) = std::str::from_utf8(&line).ok().and_then(|l| l.parse::<u32>().ok()) else { break };
            line.clear();
            // Channel, picture, luma, chroma, bytes, pixels a row, rectangle, format YCbCr 4:4:4.
            let picture = [0, at, at, at + 3840 * 2160, PICTURE as u32, 3840, 0, 0, 3840, 2160, 17u32];
            let text: &[u8] = if display(picture.as_ptr()) == 0 { b"ok\n" } else { b"no\n" };
            if libc::write(answers, text.as_ptr() as *const c_void, 3) != 3 { break }
        }
        // Without the library's own clean-up, which belongs to the viewer.
        libc::_exit(0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    const MAPS: &str = "00010000-00020000 r-xp 00000000 00:0c 5   /usr/sbin/photorenderer\n88600000-8be00000 rw-s 53c01000 00:06 2064       /dev/rtkmem\n8be00000-8f600000 rw-s 50400000 00:06 2064       /dev/rtkmem\n96fa5000-96fa6000 rw-s 00003000 00:06 2064       /dev/rtkmem\n";
    #[test] fn finds_the_areas() {
        assert_eq!(areas(MAPS), Some([0x50400000, 0x53c01000]));
        assert_eq!(areas(&MAPS[..150]), None);
        assert_eq!(areas(""), None);
    }
    #[test] fn places_stay_inside_and_apart() {
        let a = [0x50400000, 0x53c01000];
        assert_eq!(place(a, 1), 0x51bbb000);
        assert!(place(a, 1) + PICTURE as u64 <= a[1]);
        assert!(place(a, 3) + PICTURE as u64 <= a[1] + AREA);
        assert!((0..COUNT).all(|s| place(a, s) % 4096 == 0));
    }
    #[test] fn samples_stay_inside() {
        let all: Vec<usize> = samples().collect();
        assert_eq!(all.len(), SAMPLES);
        assert!(all.windows(2).all(|w| w[0] < w[1]) && all[SAMPLES - 1] < PICTURE);
    }
    #[test] fn pictures_belong_to_one_phone() {
        let (a, b): (IpAddr, IpAddr) = ("192.168.0.2".parse().unwrap(), "192.168.0.3".parse().unwrap());
        let mut s = Slots::default();
        assert!(!s.owned_by(a));
        s.take(a);
        s.filled[1] = PICTURE;
        s.reset();
        assert!(s.owned_by(a) && s.filled[1] == 0);
        s.take(b);
        assert!(!s.owned_by(a));
    }
    #[test] fn never_writes_over_the_screen() {
        let mut s = Slots { filled: [PICTURE; 4], ..Slots::default() };
        for slot in [0, 2] { assert_eq!(s.load(None, slot, 4096, &[0]), Err("in use".into())) }
        s.shown = Some(1);
        assert_eq!(s.load(None, 1, 4096, &[0]), Err("in use".into()));
        assert_eq!(s.load(None, 0, 4096, &[0]), Err("out of order".into()));
        assert_eq!(s.load(None, 0, 0, &[0]), Err("no photo on screen".into()));
        assert!(!s.ready("", 0));
    }
}
