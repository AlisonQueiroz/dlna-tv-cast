//! Lets the phone zoom the photo or video that LG's viewer has open, without reopening the viewer.
//!
//! Line protocol over TCP, one answer per command:
//!   `hello`                -> `ok tv-zoom 4`
//!   `view <scale> <x> <y>` -> zoom in percent (100 = whole) around a point of the 3840x2160 picture
//!   `show <bytes> <scale> <x> <y>` + JPEG -> replaces the picture, shown at that zoom
//!   `video <x> <y> <w> <h> <X> <Y> <W> <H>` -> shows that part of the playing video (in its own
//!                             pixels) at that place of the 1920x1080 screen
//!   `video whole`          -> the whole video again
//!   `reset`                -> the TV has opened a photo itself: show it whole and forget the pictures below, which
//!                             from now on come from this phone
//!   `load <slot> <offset> <bytes>` + bytes -> part of a picture for later in slot 0 to 3, in order;
//!                             see slots.rs for the format
//!   `flip <slot> <scale> <x> <y>` -> shows that picture at once, at that zoom
//!   `clip <width> <height> <bytes> <milliseconds> <type> <address>` -> keeps a Full HD video of this
//!                             phone ready behind the photo; see clip.rs for what fits
//!   `play`                 -> shows that video in place of the photo, or goes on after `pause`
//!   `pause`, `seek <milliseconds>`
//!   `state`                -> `ok <none|loading|ready|playing|paused|ended> <position> <length>`
//!   `drop`                 -> closes the video and takes no other until `reset`: the TV is about to open
//!                             something. `flip` closes it too and brings back the photo
//! Answers `ok` or `err <why>`. It can do no more than DLNA already lets the home network do, and
//! only while LG's photo viewer is on screen.
mod bus;
mod clip;
mod dark;
mod slots;

use bus::{Bus, Feed};
use clip::{Clip, Guard, Phase};
use dark::{Dark, Now};
use serde_json::{json, Value};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{IpAddr, TcpListener, TcpStream};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const PORT: u16 = 8127;
const REPAY_AFTER: Duration = Duration::from_secs(5);
const ZOOM_LEAD: Duration = Duration::from_millis(12);
const MAX_PART: usize = 4 << 20;
const MAX_JPEG: usize = 32 << 20;
const DIR: &str = "/tmp/foto-zoom.d";
const DISPLAY: &str = "luna://com.webos.service.tv.display/";
const MEDIA: &str = "luna://com.webos.media/";
const SINK: &str = "luna://com.webos.service.videosinkmanager/";
const APP: &str = "com.webos.app.photovideo";
/// Id of the loaded video, for the next run of this program should this one die.
const NOTE: &str = "/tmp/foto-zoom.clip";
const MUTE: &str = "luna://com.webos.service.tv.avblock/";
/// How long the display needs to set up a video that it has to turn.
const TURNING: Duration = Duration::from_millis(450);
/// How long a video that the TV did not confirm may take to turn up.
const LOST_FOR: Duration = Duration::from_secs(30);
/// No video after `drop` for this long: the TV is opening something.
const CLOSED_FOR: Duration = Duration::from_secs(30);
const RENDERER: &str = "luna://com.webos.service.photorenderer/";

struct Viewer { bus: Bus, pipeline: Option<String>, video: Option<(String, Instant)>, count: u32, slots: slots::Slots, zoom: Option<(i64, i64, i64)>,
    /// With its messages and those about the program in front.
    clip: Option<(Clip, Feed, Feed)>,
    /// A video on its way out. Its memory is only free when the TV no longer lists it.
    leaving: Option<String>,
    /// When to give the photo back what a video was lent.
    repay: Option<(String, Instant)>,
    /// The last switch, until the picture is seen to have appeared.
    dark: Option<Dark>,
    /// Picture that came back after a video, and how many times to show it again: the display loses
    /// it, and shows green, when it comes while the display is still changing over.
    again: Option<(usize, u32)>,
    watched: bool,
    /// Videos of LG's viewer before a call to load one that the TV did not answer: what comes later is ours.
    lost: Option<(Vec<String>, Instant)>,
    /// A phone is about to have the TV open something; no video until it says `reset`, or until then.
    closed: Option<(IpAddr, Instant)>,
}

/// Id of the photo (`kind` photo) or video (`kind` media) LG's viewer has on screen.
fn pipeline(all: &Value, kind: &str) -> Option<String> {
    all.as_array()?.iter()
        .find(|p| p["type"] == kind && p["is_foreground"] == true && p["currentAppId"] == APP)
        .and_then(|p| p["id"].as_str()).map(String::from)
}

/// Part of a video and its place on the 1920x1080 screen: x, y, width, height of each.
type Window = ([i64; 4], [i64; 4]);

/// None unless both lie within a video of up to 8K and within the screen: the TV goes black otherwise.
fn parse_window(rest: &str) -> Option<Window> {
    let n: Vec<i64> = rest.split_whitespace().map(|v| v.parse().ok()).collect::<Option<_>>()?;
    if n.len() != 8 { return None }
    let inside = |r: &[i64], w: i64, h: i64| r[0] >= 0 && r[1] >= 0 && r[2] >= 16 && r[3] >= 16 && r[2] <= w && r[3] <= h && r[0] <= w - r[2] && r[1] <= h - r[3];
    if !inside(&n[..4], 8192, 8192) || !inside(&n[4..], 1920, 1080) { return None }
    Some(([n[0], n[1], n[2], n[3]], [n[4], n[5], n[6], n[7]]))
}

fn region(r: [i64; 4]) -> Value { json!({ "positionX": r[0], "positionY": r[1], "width": r[2], "height": r[3] }) }

/// Frames of the video layer so far, from the interrupt that starts each of them.
fn frames(interrupts: &str) -> Option<u64> {
    let line = interrupts.lines().find(|l| l.contains("VGIP ISR"))?;
    Some(line.split_whitespace().skip(1).map_while(|n| n.parse::<u64>().ok()).sum())
}

/// Waits for the start of the next frame.
fn next_frame() -> Instant {
    let now = || std::fs::read_to_string("/proc/interrupts").ok().as_deref().and_then(frames);
    let (first, end) = (now(), Instant::now() + Duration::from_millis(40));
    while first.is_some() && now() == first && Instant::now() < end { unsafe { libc::usleep(300); } }
    Instant::now()
}

/// `<slot> <offset> <bytes>` of a part that lies within the picture.
fn parse_part(rest: &str) -> Option<(usize, usize, usize)> {
    let n: Vec<usize> = rest.split_whitespace().map(|v| v.parse().ok()).collect::<Option<_>>()?;
    if n.len() != 3 || n[0] >= slots::COUNT || n[2] == 0 || n[2] > MAX_PART || n[1] > slots::PICTURE || n[2] > slots::PICTURE - n[1] { return None }
    Some((n[0], n[1], n[2]))
}

fn parse_flip(rest: &str) -> Option<(usize, (i64, i64, i64))> {
    let (slot, view) = rest.split_once(' ')?;
    Some((slot.parse().ok().filter(|s| *s < slots::COUNT)?, parse_view(view)?))
}

/// Call that shows part of the picture on the whole screen. The viewer's own call for it does the
/// same later and less evenly.
fn aim(id: &str, (scale, x, y): (i64, i64, i64)) -> (String, Value) {
    let (w, h) = (3840 * 100 / scale, 2160 * 100 / scale);
    let from = [(x - w / 2).clamp(0, 3840 - w), (y - h / 2).clamp(0, 2160 - h), w, h];
    (format!("{DISPLAY}setCustomDisplayWindow"), json!({ "context": id, "sink": "MAIN", "fullScreen": true, "sourceInput": region(from), "displayOutput": region([0, 0, 1920, 1080]) }))
}

/// `<scale> <x> <y>`, kept within what the picture has.
fn parse_view(rest: &str) -> Option<(i64, i64, i64)> {
    let mut n = rest.split_whitespace().map(|v| v.parse::<i64>().ok());
    let (s, x, y) = (n.next()??, n.next()??, n.next()??);
    if n.next().is_some() { return None }
    let s = s.clamp(100, 2000);
    let (w, h) = (3840 * 100 / s / 2, 2160 * 100 / s / 2);
    Some((s, x.clamp(w, 3840 - w), y.clamp(h, 2160 - h)))
}

impl Viewer {
    fn new(bus: Bus) -> Viewer {
        Viewer { bus, pipeline: None, video: None, count: 0, slots: Default::default(), zoom: None, clip: None, leaving: None, repay: None, dark: None, again: None, watched: false, lost: None, closed: None }
    }

    fn list(&self) -> Value { self.bus.ask(&format!("{MEDIA}getActivePipelines"), json!({}), Duration::from_secs(2)).unwrap_or(Value::Null) }

    /// Asks and wants to hear yes.
    fn order(&self, uri: &str, arg: Value) -> Result<Value, String> {
        match self.bus.ask(uri, arg, Duration::from_secs(3)) {
            Some(a) if a["returnValue"] == true => Ok(a),
            Some(a) => Err(a["errorText"].as_str().unwrap_or("refused").into()),
            None => Err("no answer from the TV".into()),
        }
    }

    fn clip_on_screen(&self) -> bool { self.clip.as_ref().map_or(false, |(c, ..)| c.on_screen) }

    /// Reads the messages about the video. Closes it when it failed, or when LG's viewer is no longer in front.
    fn pump(&mut self) {
        let Some((clip, news, front)) = self.clip.as_mut() else { return };
        for e in self.bus.news(news) { clip.event(&e) }
        let away = self.bus.news(front).iter().filter_map(|e| e["appId"].as_str()).last().map_or(false, |a| a != APP);
        if away || !self.slots.mapped() { self.close_clip() } else if clip.phase == Phase::Failed { self.drop_clip() }
    }

    /// Makes sure that the video keeps 4K away. Closes it when that does not work.
    fn guard(&mut self) {
        let Some((clip, ..)) = self.clip.as_mut() else { return };
        let Some(since) = clip.unguarded() else { return };
        let id = clip.id.clone();
        match clip::guard(&self.list(), &id) {
            Guard::Safe => if let Some((clip, ..)) = self.clip.as_mut() { clip.guarded = true },
            _ if since > Duration::from_secs(2) => self.drop_clip(),
            Guard::Lacks(what) => {
                self.bus.send(&format!("{MEDIA}acquire"), json!({ "connectionId": id, "resources": Value::from(vec![what]).to_string() }));
                self.bus.run_until(Instant::now() + Duration::from_millis(2));
            }
            Guard::Unknown => {}
        }
    }

    /// Closes the video. The photo comes back first: LG's viewer does not connect it to the screen
    /// again by itself, not even for another photo.
    fn drop_clip(&mut self) {
        if let Some((clip, ..)) = self.clip.as_ref().filter(|(c, ..)| c.on_screen) {
            let photo = clip.photo.clone();
            if self.slots.mapped() { let _ = self.bring_back(&photo, None, (100, 1920, 1080)); }
        }
        self.close_clip();
    }

    fn close_clip(&mut self) {
        if self.dark.as_ref().map_or(false, |d| self.clip.as_ref().map_or(false, |(c, ..)| c.id == d.context)) { self.dark = None }
        let Some((clip, news, front)) = self.clip.take() else { return };
        self.bus.hush(news);
        self.bus.hush(front);
        self.bus.send(&format!("{MEDIA}unload"), json!({ "mediaId": clip.id }));
        self.bus.run_until(Instant::now() + Duration::from_millis(2));
        self.leaving = Some(clip.id);
        self.repay = Some((clip.photo, Instant::now() + REPAY_AFTER));
    }

    /// Waits until the TV has taken back the memory of the last video.
    fn left(&mut self, wait: Duration) -> bool {
        let end = Instant::now() + wait;
        let mut asked = Instant::now();
        while let Some((before, since)) = self.lost.clone() {
            let all = self.list();
            if let Some(id) = clip::newcomer(&all, &before) {
                let _ = std::fs::write(NOTE, &id);
                self.bus.send(&format!("{MEDIA}unload"), json!({ "mediaId": id }));
                self.leaving = Some(id);
                self.lost = None;
            } else if since.elapsed() > LOST_FOR {
                self.lost = None;
            } else if Instant::now() > end {
                return false
            } else {
                std::thread::sleep(Duration::from_millis(30));
            }
        }
        while let Some(id) = self.leaving.clone() {
            let all = self.list();
            if all.is_array() && !all.as_array().unwrap().iter().any(|p| p["id"] == id.as_str()) {
                self.leaving = None;
                let _ = std::fs::remove_file(NOTE);
            } else {
                if wait.is_zero() || asked.elapsed() > Duration::from_millis(700) {
                    asked = Instant::now();
                    self.bus.send(&format!("{MEDIA}unload"), json!({ "mediaId": id }));
                    self.bus.run_until(Instant::now() + Duration::from_millis(2));
                }
                if Instant::now() > end { return false }
                std::thread::sleep(Duration::from_millis(30));
            }
        }
        true
    }

    fn mute(&self, context: &str, on: bool) {
        self.bus.send(&format!("{MUTE}{}", if on { "startMute" } else { "stopMute" }), json!({ "context": context, "muteOwner": "org.casa.fotozoom", "video": true, "audio": false }));
        self.bus.run_until(Instant::now() + Duration::from_millis(2));
    }

    fn check_dark(&mut self) {
        if let Some((slot, left)) = self.again.take().filter(|(slot, _)| self.slots.shown == Some(*slot) && !self.clip_on_screen()) {
            // Until the screen is no longer black, and a little longer.
            let left = if self.dark.is_some() { left } else { left - 1 };
            if self.slots.show(slot).is_ok() && left > 0 { self.again = Some((slot, left)) }
        }
        let Some(dark) = self.dark.as_mut() else { return };
        match dark.look() {
            Now::Waiting => {}
            Now::Seen => self.dark = None,
            Now::AskAgain => {
                let context = dark.context.clone();
                self.mute(&context, true);
                self.bus.run_until(Instant::now() + Duration::from_millis(30));
                self.mute(&context, false);
            }
        }
    }

    /// Once in a while as long as there is a video or something to put in order after it.
    fn tick(&mut self) -> bool {
        self.pump();
        if self.clip.is_none() && self.left(Duration::ZERO) {
            if let Some((photo, _)) = self.repay.take_if(|(_, at)| Instant::now() > *at) {
                let missing = clip::missing(&self.list(), &photo);
                if !missing.is_empty() { self.bus.send(&format!("{MEDIA}acquire"), json!({ "connectionId": photo, "resources": Value::from(missing).to_string() })) }
                self.bus.run_until(Instant::now() + Duration::from_millis(2));
            }
        }
        self.watched = self.dark.is_some() || self.again.is_some() || self.clip.is_some() || self.leaving.is_some() || self.lost.is_some() || self.repay.is_some();
        self.watched
    }

    fn load_clip(&mut self, order: &clip::Order) -> Result<(), String> {
        self.pump();
        if self.clip_on_screen() { return Err("video on screen".into()) }
        if self.closed.map_or(false, |(_, until)| Instant::now() < until) { return Err("TV is opening something".into()) }
        self.drop_clip();
        if !self.left(Duration::from_secs(4)) { return Err("last video still closing".into()) }
        self.repay = None;
        let all = self.list();
        let photo = pipeline(&all, "photo").ok_or("no photo on screen")?;
        self.slots.attach(&photo)?;
        let spare = clip::spare(&all, &photo).ok_or("photo without its resources")?;
        // From here on to be given back.
        self.repay = Some((photo.clone(), Instant::now() + REPAY_AFTER));
        if !spare.is_empty() { self.order(&format!("{MEDIA}release"), json!({ "connectionId": photo, "resources": Value::from(spare).to_string() }))?; }
        let answer = self.bus.ask(&format!("{MEDIA}load"), clip::load_call(order), Duration::from_secs(6));
        let Some(answer) = answer else {
            // The TV may still load it.
            self.lost = Some((clip::videos(&all), Instant::now()));
            return Err("no answer from the TV".into());
        };
        let id = answer["mediaId"].as_str().filter(|i| answer["returnValue"] == true && !i.is_empty()).ok_or("video refused")?.to_string();
        let _ = std::fs::write(NOTE, &id);
        let news = self.bus.hear(&format!("{MEDIA}subscribe"), json!({ "mediaId": id }));
        let front = self.bus.hear("luna://com.webos.applicationManager/getForegroundAppInfo", json!({ "subscribe": true }));
        match (news, front) {
            (Some(news), Some(front)) => { self.clip = Some((Clip::new(id, photo, order.length), news, front)); Ok(()) }
            (news, front) => {
                for f in [news, front].into_iter().flatten() { self.bus.hush(f) }
                self.bus.send(&format!("{MEDIA}unload"), json!({ "mediaId": id }));
                self.leaving = Some(id);
                Err("TV does not report about the video".into())
            }
        }
    }

    fn play(&mut self) -> Result<(), String> {
        let end = Instant::now() + Duration::from_secs(6);
        loop {
            self.pump();
            match self.clip.as_ref().map(|(c, ..)| c.phase) {
                None => return Err("no video".into()),
                Some(Phase::Loading) if Instant::now() > end => { self.drop_clip(); return Err("video does not load".into()) }
                Some(Phase::Loading) => self.bus.run_until(Instant::now() + Duration::from_millis(5)),
                _ => break,
            }
        }
        let clip = &mut self.clip.as_mut().unwrap().0;
        let id = clip.id.clone();
        let again = clip.phase == Phase::Ended;
        let first = !clip.on_screen;
        clip.phase = Phase::Playing;
        if !first {
            if again { clip.position = 0; self.bus.send(&format!("{MEDIA}seek"), json!({ "mediaId": id, "position": 0 })) }
            return self.order(&format!("{MEDIA}play"), json!({ "mediaId": id })).map(|_| ());
        }
        clip.on_screen = true;
        let picture = clip.picture();
        let turned = clip.turned();
        self.again = None;
        self.video = None;
        self.zoom = None;
        self.dark = Dark::start(&id);
        // The display would not show it: it is asked to before it is ready to turn a video.
        if turned { self.mute(&id, true) }
        let shown = self.order(&format!("{SINK}connect"), json!({ "context": id, "sinkType": "MAIN" })).and_then(|_| {
            self.bus.send(&format!("{MEDIA}notifyForeground"), json!({ "connectionId": id }));
            self.bus.send(&format!("{MEDIA}play"), json!({ "mediaId": id }));
            self.bus.send(&format!("{DISPLAY}private/setMediaVideoData"), picture);
            self.bus.send("luna://com.webos.service.tv.sound/setMediaAudioData", json!({ "context": id, "audio": { "immersive": "none" } }));
            self.order(&format!("{DISPLAY}setDisplayWindow"), json!({ "context": id, "fullScreen": true, "displayOutput": region([0, 0, 1920, 1080]) }))
        });
        if shown.is_err() { self.drop_clip(); return shown.map(|_| ()) }
        if turned {
            self.bus.run_until(Instant::now() + TURNING);
            self.mute(&id, false);
        }
        if let Some(d) = self.dark.as_mut() { d.asked() }
        shown.map(|_| ())
    }

    fn pause(&mut self) -> Result<(), String> {
        self.pump();
        let clip = self.clip.as_mut().map(|(c, ..)| c).filter(|c| c.on_screen).ok_or("no video")?;
        if clip.phase == Phase::Ended { return Ok(()) }
        clip.phase = Phase::Paused;
        let id = clip.id.clone();
        self.order(&format!("{MEDIA}pause"), json!({ "mediaId": id })).map(|_| ())
    }

    fn seek(&mut self, to: u64) -> Result<(), String> {
        self.pump();
        let clip = self.clip.as_mut().map(|(c, ..)| c).filter(|c| c.on_screen).ok_or("no video")?;
        let (id, ended) = (clip.id.clone(), clip.phase == Phase::Ended);
        // A video that has ended goes on from there.
        if ended { clip.phase = Phase::Playing }
        clip.position = to.min(clip.length);
        self.order(&format!("{MEDIA}seek"), json!({ "mediaId": id, "position": to }))?;
        if ended { self.bus.send(&format!("{MEDIA}play"), json!({ "mediaId": id })) }
        Ok(())
    }

    fn state(&mut self) -> String {
        self.pump();
        self.clip.as_ref().map_or("none 0 0".into(), |(c, ..)| c.status())
    }

    /// Brings the photo back in place of the video, with the picture of `slot`.
    fn flip_back(&mut self, photo: &str, slot: usize, v: (i64, i64, i64)) -> Result<(), String> {
        let done = self.bring_back(photo, Some(slot), v);
        self.close_clip();
        done
    }

    /// Connects the photo to the screen again, with the picture it had when there is no `slot`.
    fn bring_back(&mut self, photo: &str, slot: Option<usize>, v: (i64, i64, i64)) -> Result<(), String> {
        let slot = slot.or(self.slots.shown);
        self.zoom = None;
        self.dark = Dark::start(photo);
        let mut turned = false;
        if let Some((clip, ..)) = self.clip.as_mut() {
            clip.on_screen = false;
            turned = clip.turned();
            let video = clip.id.clone();
            self.bus.send(&format!("{MEDIA}pause"), json!({ "mediaId": video }));
            if turned {
                self.mute(photo, true);
                let _ = self.order(&format!("{SINK}disconnect"), json!({ "context": video }));
            }
        }
        let connected = self.order(&format!("{SINK}connect"), json!({ "context": photo, "sinkType": "MAIN" }));
        if connected.is_err() && turned { self.mute(photo, false) }
        connected?;
        self.bus.send(&format!("{DISPLAY}private/setMediaVideoData"), json!({ "context": photo, "content": "photo", "video": { "width": 3840, "height": 2160, "frameRate": 60,
            "data3D": { "currentPattern": "2d", "originalPattern": "2d", "typeLR": "LR" }, "pixelAspectRatio": { "width": 1, "height": 1 }, "scanType": "VIDEO_PROGRESSIVE", "specificRendering": "none", "rotation": "0" } }));
        let (uri, window) = aim(photo, v);
        let aimed = self.order(&uri, window);
        let show = |s: &mut Self| slot.map_or(Ok(()), |n| s.slots.show(n));
        let mut shown = show(self);
        if turned {
            // A picture that arrives while the display is still turning comes out green.
            self.bus.run_until(Instant::now() + TURNING);
            shown = show(self);
            self.mute(photo, false);
        }
        aimed.and(shown)?;
        if let Some(d) = self.dark.as_mut() { d.asked() }
        self.again = slot.map(|s| (s, 10));
        self.zoom = Some(v);
        Ok(())
    }

    fn find(&mut self) -> Result<String, String> {
        let all = self.list();
        self.pipeline = pipeline(&all, "photo");
        self.pipeline.clone().ok_or_else(|| "no photo on screen".into())
    }

    fn draw(&self, id: &str, wait: u64) -> Result<(), String> {
        match self.bus.ask(&format!("{RENDERER}drawPhoto"), json!({ "pipelineID": id }), Duration::from_secs(wait)) {
            Some(a) if a["returnValue"] == true => Ok(()),
            Some(a) => Err(a["errorText"].as_str().unwrap_or("not drawn").into()),
            None => Err("no answer from the viewer".into()),
        }
    }

    fn place(&self, id: &str, (scale, x, y): (i64, i64, i64)) {
        self.bus.send(&format!("{RENDERER}setScaleProperty"), json!({ "pipelineID": id, "scaleFactor": scale }));
        self.bus.send(&format!("{RENDERER}setTranslationProperty"), json!({ "pipelineID": id, "x": x, "y": y }));
    }

    fn load(&mut self, slot: usize, offset: usize, bytes: &[u8]) -> Result<(), String> {
        let id = if offset == 0 { Some(self.find()?) } else { None };
        self.slots.load(id.as_deref(), slot, offset, bytes)
    }

    fn flip(&mut self, slot: usize, v: (i64, i64, i64)) -> Result<(), String> {
        let id = self.find()?;
        if !self.slots.ready(&id, slot) { return Err("not loaded".into()) }
        self.slots.prepare()?;
        self.pump();
        if self.clip_on_screen() { return self.flip_back(&id, slot, v) }
        if self.zoom == Some(v) { return self.slots.show(slot) }
        // Both changes have to reach the screen in the same frame. Measured with captures: they do
        // when the zoom is sent at the start of a frame and the picture 0 to 25 ms later.
        self.zoom = None;
        let start = next_frame();
        let (uri, window) = aim(&id, v);
        self.bus.send(&uri, window);
        self.bus.run_until(start + ZOOM_LEAD);
        self.slots.show(slot)?;
        self.zoom = Some(v);
        Ok(())
    }

    fn view(&mut self, v: (i64, i64, i64)) -> Result<(), String> {
        if self.clip_on_screen() { return Err("video on screen".into()) }
        self.zoom = None;
        let done = self.zoom_to(v);
        if done.is_ok() { self.zoom = Some(v) }
        done
    }

    fn zoom_to(&mut self, v: (i64, i64, i64)) -> Result<(), String> {
        let ask = |s: &Self, id: &str| {
            let (uri, window) = aim(id, v);
            match s.bus.ask(&uri, window, Duration::from_secs(3)) {
                Some(a) if a["returnValue"] == true => Ok(()),
                Some(a) => Err(a["errorText"].as_str().unwrap_or("refused").to_string()),
                None => Err("no answer from the display".into()),
            }
        };
        if let Some(id) = self.pipeline.clone() { if ask(self, &id).is_ok() { return Ok(()) } }
        let id = self.find()?;
        ask(self, &id)
    }

    /// None shows the whole video again.
    fn video(&mut self, w: Option<Window>) -> Result<(), String> {
        // Asked again after a while: another video has another id.
        let own = self.clip.as_ref().filter(|(c, ..)| c.on_screen).map(|(c, ..)| (c.id.clone(), Instant::now()));
        let id = match own.or(self.video.take()) {
            Some((id, seen)) if seen.elapsed() < Duration::from_secs(1) => id,
            _ => {
                pipeline(&self.list(), "media").ok_or("no video on screen")?
            }
        };
        let (call, body) = match w {
            Some((from, to)) => ("setCustomDisplayWindow", json!({ "context": id, "sink": "MAIN", "fullScreen": false, "sourceInput": region(from), "displayOutput": region(to) })),
            None => ("setDisplayWindow", json!({ "context": id, "fullScreen": true, "displayOutput": region([0, 0, 1920, 1080]) })),
        };
        match self.bus.ask(&format!("{DISPLAY}{call}"), body, Duration::from_secs(3)) {
            Some(a) if a["returnValue"] == true => { self.video = Some((id, Instant::now())); Ok(()) }
            Some(a) => Err(a["errorText"].as_str().unwrap_or("refused").into()),
            None => Err("no answer from the display".into()),
        }
    }

    fn show(&mut self, jpeg: &[u8], v: (i64, i64, i64)) -> Result<(), String> {
        if !jpeg.starts_with(&[0xFF, 0xD8, 0xFF]) { return Err("not a JPEG".into()) }
        if self.clip_on_screen() { return Err("video on screen".into()) }
        let id = self.find()?;
        self.slots.reset();
        self.zoom = None;
        self.count += 1;
        // A new name each time: the viewer takes the same name for the same picture.
        let path = format!("{DIR}/{}-{}.jpg", std::process::id(), self.count);
        std::fs::create_dir_all(DIR).and_then(|_| std::fs::write(&path, jpeg)).map_err(|e| { let _ = std::fs::remove_file(&path); e.to_string() })?;
        let set = self.bus.ask(&format!("{RENDERER}setFilePath"), json!({ "pipelineID": id, "uri": path }), Duration::from_secs(5));
        if set.as_ref().map_or(false, |a| a["returnValue"] != true) {
            let _ = std::fs::remove_file(&path);
            return Err("picture refused".into());
        }
        let done = if set.is_some() {
            self.bus.send(&format!("{RENDERER}setTransitionProperty"), json!({ "pipelineID": id, "transition": { "type": "disable", "duration": 500, "direction": "left" } }));
            self.place(&id, v);
            // The viewer leaves out a zoom that it thinks it has already, so tell the display too.
            self.draw(&id, 10).and_then(|_| self.zoom_to(v))
        } else {
            Err("no answer from the viewer".into())
        };
        // The viewer reads the file again when it returns to the screen, so the last one stays.
        // Everything else goes, also what an earlier run of this program left.
        for old in std::fs::read_dir(DIR).into_iter().flatten().flatten().map(|f| f.path()).filter(|f| *f != std::path::Path::new(&path)) { let _ = std::fs::remove_file(old); }
        done
    }
}

/// `picture` is held while a picture is received and shown, so only one is ever in memory.
fn serve(client: TcpStream, viewer: &Arc<Mutex<Viewer>>, picture: &Mutex<()>) -> std::io::Result<()> {
    client.set_nodelay(true)?;
    let phone = client.peer_addr()?.ip();
    client.set_read_timeout(Some(Duration::from_secs(1800)))?;
    let mut out = client.try_clone()?;
    let mut input = BufReader::new(client);
    loop {
        let mut line = String::new();
        if (&mut input).take(400).read_line(&mut line)? == 0 { return Ok(()) }
        let (word, rest) = line.trim().split_once(' ').unwrap_or((line.trim(), ""));
        let mut say = "ok\n".to_string();
        let answer = match word {
            "hello" => Ok(()),
            "view" => match parse_view(rest) { Some(v) => viewer.lock().unwrap().view(v), None => Err("bad view".into()) },
            "video" if rest == "whole" => viewer.lock().unwrap().video(None),
            "video" => match parse_window(rest) { Some(w) => viewer.lock().unwrap().video(Some(w)), None => Err("bad window".into()) },
            "reset" => { let mut v = viewer.lock().unwrap(); if v.closed.map_or(false, |(by, _)| by == phone) { v.closed = None }
                v.drop_clip(); v.slots.take(phone);
                // The viewer opens a photo with the zoom that the last one had.
                let _ = v.view((100, 1920, 1080));
                Ok(())
            }
            "flip" => match parse_flip(rest) { Some((slot, v)) => {
                    let mut viewer = viewer.lock().unwrap();
                    if viewer.slots.owned_by(phone) { viewer.flip(slot, v) } else { Err("not loaded".into()) }
                }
                None => Err("bad flip".into()) },
            "clip" => match clip::parse(rest, &phone.to_string()) {
                Some(order) => {
                    let mut v = viewer.lock().unwrap();
                    if v.slots.owned_by(phone) { let done = v.load_clip(&order); watch(viewer, &mut v); done } else { Err("another phone".into()) }
                }
                None => Err("does not fit".into()),
            },
            "play" | "pause" | "seek" if !viewer.lock().unwrap().slots.owned_by(phone) => Err("another phone".into()),
            "play" => { let mut v = viewer.lock().unwrap(); let done = v.play(); watch(viewer, &mut v); done }
            "pause" => viewer.lock().unwrap().pause(),
            "seek" => match rest.parse() { Ok(to) => viewer.lock().unwrap().seek(to), Err(_) => Err("bad place".into()) },
            // 4K may follow, for which the TV needs the memory: waits for it. Any phone may ask, as it may open 4K.
            "drop" => { let mut v = viewer.lock().unwrap(); v.closed = Some((phone, Instant::now() + CLOSED_FOR)); v.drop_clip(); let gone = v.left(Duration::from_secs(4)); watch(viewer, &mut v); if gone { Ok(()) } else { Err("video still closing".into()) } }
            "state" => { say = format!("ok {}\n", viewer.lock().unwrap().state()); Ok(()) }
            "load" => match parse_part(rest) {
                Some((slot, offset, n)) => {
                    let _one = picture.lock().unwrap();
                    let mut part = vec![0; n];
                    if input.read_exact(&mut part).is_err() { return Ok(()) }
                    let mut viewer = viewer.lock().unwrap();
                    if viewer.slots.owned_by(phone) { viewer.load(slot, offset, &part) } else { Err("another phone".into()) }
                }
                None => return Ok(()),
            },
            "show" => match rest.split_once(' ').and_then(|(n, v)| Some((n.parse::<usize>().ok()?, parse_view(v)?))) {
                Some((n, v)) if n <= MAX_JPEG => {
                    let _one = picture.lock().unwrap();
                    let mut jpeg = Vec::new();
                    if (&mut input).take(n as u64).read_to_end(&mut jpeg)? < n { return Ok(()) }
                    viewer.lock().unwrap().show(&jpeg, v)
                }
                // The bytes that follow cannot be told from commands: drop the connection.
                _ => return Ok(()),
            },
            _ => return Ok(()),
        };
        let text = match answer {
            Ok(()) if word == "hello" => "ok tv-zoom 4\n".to_string(),
            Ok(()) => say,
            Err(why) => format!("err {why}\n"),
        };
        out.write_all(text.as_bytes())?;
    }
}

/// Looks after the video until everything about it is settled, also when the phone is gone.
fn watch(viewer: &Arc<Mutex<Viewer>>, held: &mut Viewer) {
    if held.watched || !(held.dark.is_some() || held.again.is_some() || held.clip.is_some() || held.leaving.is_some() || held.lost.is_some() || held.repay.is_some()) { return }
    let viewer = viewer.clone();
    held.watched = std::thread::Builder::new().stack_size(128 << 10).spawn(move || {
        let mut turn = 0u32;
        let mut quick = false;
        loop {
            std::thread::sleep(Duration::from_millis(if quick { 10 } else { 100 }));
            let mut v = viewer.lock().unwrap();
            v.check_dark();
            quick = v.again.is_some();
            if quick { continue }
            turn = turn.wrapping_add(1);
            // Another program may be about to use the photo's memory for 4K: ours has to go at once.
            let closed = v.clip.is_some() && !v.slots.mapped();
            v.guard();
            if (closed || turn % 5 == 0) && !v.tick() { break }
        }
    }).is_ok();
}

fn local(ip: IpAddr) -> bool {
    match ip { IpAddr::V4(v) => v.is_private() || v.is_loopback(), IpAddr::V6(_) => false }
}

fn main() {
    if std::env::args().nth(1).as_deref() == Some("switch") { return slots::switch_loop() }
    let bus = Bus::open("org.casa.fotozoom").unwrap_or_else(|e| { eprintln!("bus: {e}"); std::process::exit(1) });
    let listener = TcpListener::bind(("0.0.0.0", PORT)).unwrap_or_else(|e| { eprintln!("port: {e}"); std::process::exit(1) });
    let viewer = Arc::new(Mutex::new(Viewer::new(bus)));
    if let Ok(id) = std::fs::read_to_string(NOTE) {
        let mut v = viewer.lock().unwrap();
        let _ = v.order(&format!("{MEDIA}unload"), json!({ "mediaId": id }));
        v.leaving = Some(id);
        // It may have been on screen.
        if let Some(photo) = pipeline(&v.list(), "photo") { let _ = v.bring_back(&photo, None, (100, 1920, 1080)); }
        watch(&viewer, &mut v);
    }
    let picture = Arc::new(Mutex::new(()));
    let mut current: Option<TcpStream> = None;
    for client in listener.incoming().flatten() {
        if !client.peer_addr().map_or(false, |a| local(a.ip())) { continue }
        // One phone at a time; the latest wins, so a lost connection never blocks a new one.
        if let Some(old) = current.take() { let _ = old.shutdown(std::net::Shutdown::Both); }
        let Ok(copy) = client.try_clone() else { continue };
        current = client.try_clone().ok();
        let (viewer, picture) = (viewer.clone(), picture.clone());
        let _ = std::thread::Builder::new().stack_size(128 << 10).spawn(move || {
            let _ = serve(client, &viewer, &picture);
            // `current` holds a copy too, so dropping ours would not hang up.
            let _ = copy.shutdown(std::net::Shutdown::Both);
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn finds_the_photo() {
        let all = json!([{ "type": "tv", "id": "a", "is_foreground": false }, { "type": "photo", "id": "b", "is_foreground": true, "currentAppId": "com.webos.app.photovideo" }]);
        assert_eq!(pipeline(&all, "photo").as_deref(), Some("b"));
        assert_eq!(pipeline(&all, "media"), None);
        assert_eq!(pipeline(&json!([{ "type": "photo", "id": "b", "is_foreground": false, "currentAppId": "com.webos.app.photovideo" }]), "photo"), None);
        assert_eq!(pipeline(&Value::Null, "photo"), None);
    }
    #[test] fn counts_frames() {
        assert_eq!(frames("  4: 9 9 9 9 GICv3 27 Edge arch_timer\n 12:     179278     180057     181537     180935     GICv3  38 Level     VGIP ISR, OnlineMeasure ISR\n"), Some(721807));
        assert_eq!(frames("nothing"), None);
    }
    #[test] fn aims_inside() {
        assert_eq!(aim("a", (100, 1920, 1080)).1["sourceInput"], region([0, 0, 3840, 2160]));
        assert_eq!(aim("a", (400, 850, 550)).1["sourceInput"], region([370, 280, 960, 540]));
        for s in 100..2001 { let (x, y) = (3840, 2160); let (s, x, y) = parse_view(&format!("{s} {x} {y}")).unwrap();
            let r = aim("a", (s, x, y)).1["sourceInput"].clone(); assert!(r["positionX"].as_i64().unwrap() + r["width"].as_i64().unwrap() <= 3840 && r["positionY"].as_i64().unwrap() + r["height"].as_i64().unwrap() <= 2160); }
    }
    #[test] fn parts_stay_inside() {
        assert_eq!(parse_part("3 0 2097152"), Some((3, 0, 2097152)));
        assert_eq!(parse_part("0 24883199 1"), Some((0, 24883199, 1)));
        for bad in ["", "4 0 1", "0 0 0", "0 0 4194305", "0 24883200 1", "0 24883199 2", "0 -1 1", "0 4294967295 4096", "0 0 1 1"] { assert_eq!(parse_part(bad), None, "{bad}") }
        assert_eq!(parse_flip("2 100 1920 1080"), Some((2, (100, 1920, 1080))));
        for bad in ["4 100 1920 1080", "2 100", "x 100 1 1"] { assert_eq!(parse_flip(bad), None, "{bad}") }
    }
    #[test] fn window_stays_inside() {
        assert_eq!(parse_window("960 540 1920 1080 0 0 1920 1080"), Some(([960, 540, 1920, 1080], [0, 0, 1920, 1080])));
        for bad in ["", "whole", "1 2 3", "-1 0 100 100 0 0 1920 1080", "0 0 0 100 0 0 1920 1080", "0 0 100 100 1 0 1920 1080", "0 0 9000 100 0 0 1920 1080", "9223372036854775807 0 100 100 0 0 1920 1080", "0 0 100 100 0 0 1920 1080 5"] {
            assert_eq!(parse_window(bad), None, "{bad}");
        }
    }
    #[test] fn view_stays_inside() {
        assert_eq!(parse_view("200 0 5000"), Some((200, 960, 1620)));
        assert_eq!(parse_view("50 7 7"), Some((100, 1920, 1080)));
        assert_eq!(parse_view("200 1"), None);
        assert_eq!(parse_view("200 1 2 3"), None);
        assert_eq!(parse_view("x 1 2"), None);
    }
}
