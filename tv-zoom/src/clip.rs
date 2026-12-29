//! A Full HD video kept ready behind the photo on screen, so that changing between them takes half a
//! second instead of several.
//!
//! LG's viewer closes the photo before it opens a video. Both fit only because of these limits of the
//! TV, seen in the log of its video processor:
//! - The decoder has 176 MB for pictures. An open photo borrows 112 of them, which leaves 64. Full HD
//!   video of any kind takes 51 to 59 MB; 4K takes at least 125 and brings the TV down (it restarts).
//! - The TV hands out 4 `IP1`. Full HD takes at most 2, 4K 3 or 4. LG's photo holds all of them without
//!   need, so two are given away. The other two always stay with the photo: they make the TV itself
//!   close the photo before any other program can load 4K. The video holds two for the same reason.
use serde_json::{json, Value};
use std::time::{Duration, Instant};

const PHOTO_KEEPS: usize = 2;
const CLIP_HOLDS: usize = 2;
/// Largest picture that fits, as the decoder rounds it.
const PIXELS: u32 = 2048 * 1088;

#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Phase { Loading, Ready, Playing, Paused, Ended, Failed }

impl Phase {
    pub fn name(self) -> &'static str {
        match self { Phase::Loading => "loading", Phase::Ready => "ready", Phase::Playing => "playing", Phase::Paused => "paused", Phase::Ended => "ended", Phase::Failed => "failed" }
    }
}

pub struct Clip {
    pub id: String,
    pub photo: String,
    pub phase: Phase,
    /// Milliseconds.
    pub position: u64,
    pub length: u64,
    pub on_screen: bool,
    /// Holds what keeps 4K away.
    pub guarded: bool,
    ready: Option<Instant>,
    info: Value,
}

impl Clip {
    pub fn new(id: String, photo: String, length: u64) -> Clip {
        Clip { id, photo, phase: Phase::Loading, position: 0, length, on_screen: false, guarded: false, ready: None, info: Value::Null }
    }

    /// Takes in a message about the video from the TV's media service.
    pub fn event(&mut self, e: &Value) {
        if e["loadCompleted"].is_object() && self.phase == Phase::Loading { self.phase = Phase::Ready; self.ready = Some(Instant::now()) }
        if e["videoInfo"].is_object() { self.info = e["videoInfo"].clone() }
        if let Some(d) = e["sourceInfo"]["programInfo"][0]["duration"].as_u64().filter(|d| *d > 0) { self.length = d }
        if let Some(t) = e["currentTime"]["currentTime"].as_u64() { self.position = t }
        if e["playing"].is_object() { self.phase = Phase::Playing }
        if e["paused"].is_object() && self.phase == Phase::Playing { self.phase = Phase::Paused }
        if e["endOfStream"].is_object() { self.phase = Phase::Ended; self.position = self.length }
        // 7xx: a jump that did not work; the video goes on.
        if e["error"]["errorCode"].as_i64().map_or(false, |c| !(700..800).contains(&c)) { self.phase = Phase::Failed }
        // The video is gone: closed by the TV for something else.
        if e["unloadCompleted"].is_object() || e["returnValue"] == false { self.phase = Phase::Failed }
    }

    /// For how long it has been loaded without its protection.
    pub fn unguarded(&self) -> Option<Duration> { self.ready.filter(|_| !self.guarded).map(|r| r.elapsed()) }

    pub fn status(&self) -> String { format!("{} {} {}", self.phase.name(), self.position, self.length) }

    /// Phone videos taken upright: the TV has to turn them.
    pub fn turned(&self) -> bool { self.info["rotation"].as_i64().unwrap_or(0) % 360 != 0 }

    /// What LG's viewer tells the display about a video, from what the video itself said.
    pub fn picture(&self) -> Value {
        let v = &self.info;
        let n = |v: &Value| if v.is_number() { v.clone() } else { json!(0) };
        let sei = &v["SEI"];
        let vui = &v["VUI"];
        let mut mastering = json!({});
        for k in ["displayPrimariesX0", "displayPrimariesX1", "displayPrimariesX2", "displayPrimariesY0", "displayPrimariesY1", "displayPrimariesY2", "whitePointX", "whitePointY",
            "minDisplayMasteringLuminance", "maxDisplayMasteringLuminance", "maxContentLightLevel", "maxPicAverageLightLevel"] { mastering[k] = n(&sei[k]) }
        let aspect: Vec<u64> = v["pixelAspectRatio"].as_str().unwrap_or("1:1").split(':').filter_map(|p| p.parse().ok()).collect();
        let (w, h) = if let [w, h] = aspect[..] { (w.max(1), h.max(1)) } else { (1, 1) };
        json!({ "context": self.id, "content": "movie", "video": {
            "adaptive": false, "bitRate": n(&v["bitRate"]), "frameRate": n(&v["frameRate"]), "width": n(&v["width"]), "height": n(&v["height"]),
            "data3D": { "currentPattern": "2d", "originalPattern": "2d", "typeLR": "LR" },
            "hdrType": v["hdrType"].as_str().unwrap_or("none"), "hfr": v["hfr"] == true,
            "mediaSei": mastering,
            "mediaVui": { "colorPrimaries": n(&vui["colorPrimaries"]), "matrixCoeffs": n(&vui["matrixCoeffs"]), "transferCharacteristics": n(&vui["transferCharacteristics"]), "videoFullRangeFlag": vui["videoFullRangeFlag"] == true },
            "path": "network", "pixelAspectRatio": { "width": w, "height": h }, "rotation": v["rotation"].as_i64().unwrap_or(0).to_string(),
            "scanType": if v["scanType"] == "interlaced" { "VIDEO_INTERLACED" } else { "VIDEO_PROGRESSIVE" }, "specificRendering": "none" } })
    }
}

/// `<width> <height> <bytes> <milliseconds> <type> <address>`
#[derive(PartialEq, Debug)]
pub struct Order<'a> { bytes: u64, pub length: u64, mime: &'a str, address: &'a str }

/// None unless the TV can take the video beside a photo and it comes from `phone`.
pub fn parse<'a>(rest: &'a str, phone: &str) -> Option<Order<'a>> {
    let w: Vec<&str> = rest.split(' ').collect();
    if w.len() != 6 { return None }
    let (width, height): (u32, u32) = (w[0].parse().ok()?, w[1].parse().ok()?);
    if width < 16 || height < 16 || width > 2048 || height > 2048 || width.next_multiple_of(16) * height.next_multiple_of(16) > PIXELS { return None }
    let plain = |s: &str, more: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_alphanumeric() || more.as_bytes().contains(&b));
    if !plain(w[4], "/.+-") || !w[4].starts_with("video/") || !plain(w[5], ":/.-_%") || !w[5].strip_prefix("http://")?.starts_with(&format!("{phone}:")) { return None }
    Some(Order { bytes: w[2].parse().ok()?, length: w[3].parse().ok()?, mime: w[4], address: w[5] })
}

/// The call with which LG's viewer loads a video.
pub fn load_call(o: &Order) -> Value {
    json!({ "uri": o.address, "type": "media", "payload": { "mediaTransportType": "DLNA", "option": {
        "useSeekableRanges": true, "appId": "com.webos.app.photovideo", "bufferControl": { "userBufferCtrl": false },
        "transmission": {
            "dlnaInfo": { "protocolInfo": format!("http-get:*:{}:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000", o.mime),
                "cleartextSize": "-1", "flagVal": 0x1700000, "contentLength": o.bytes.to_string(), "opVal": 1, "duration": o.length },
            "httpHeader": { "referer": "", "userAgent": "tv-zoom", "cookies": "" } } } } })
}

/// Resources of pipeline `id` in the media service's list, as (name, index).
fn held(all: &Value, id: &str) -> Vec<(String, i64)> {
    all.as_array().into_iter().flatten().filter(|p| p["id"] == id).filter_map(|p| p["resource"].as_array()).flatten()
        .filter_map(|r| Some((r["resource"].as_str()?.to_string(), r["index"].as_i64()?))).collect()
}

/// What the photo has to give away for a video, None when it lacks what protects it.
pub fn spare(all: &Value, photo: &str) -> Option<Vec<Value>> {
    let held = held(all, photo);
    let of = |name: &str| held.iter().filter(|(n, _)| n == name).map(|(_, i)| *i).collect::<Vec<_>>();
    let (ports, decoders) = (of("IP1"), of("VDEC"));
    if ports.len() < PHOTO_KEEPS { return None }
    let give = |name: &'static str, from: Vec<i64>, keep: usize| from.into_iter().skip(keep).map(move |i| json!({ "resource": name, "qty": 1, "index": i }));
    Some(give("IP1", ports, PHOTO_KEEPS).chain(give("VDEC", decoders, 1)).collect())
}

#[derive(PartialEq, Debug)]
pub enum Guard { Safe, Lacks(Value), Unknown }

/// What video `id` needs to take besides its own, so that 4K never fits next to it.
pub fn guard(all: &Value, id: &str) -> Guard {
    match held(all, id).iter().filter(|(n, _)| n == "IP1").count() {
        0 => Guard::Unknown,
        n if n < CLIP_HOLDS => Guard::Lacks(json!({ "resource": "IP1", "qty": CLIP_HOLDS - n })),
        _ => Guard::Safe,
    }
}

/// Ids of the videos in the list.
pub fn videos(all: &Value) -> Vec<String> {
    all.as_array().into_iter().flatten().filter(|p| p["type"] == "media").filter_map(|p| p["id"].as_str()).map(String::from).collect()
}

/// A video of LG's viewer that was not there `before`.
pub fn newcomer(all: &Value, before: &[String]) -> Option<String> {
    let ours: Vec<Value> = all.as_array()?.iter().filter(|p| ["appId", "currentAppId"].iter().any(|k| p[*k] == "com.webos.app.photovideo")).cloned().collect();
    videos(&Value::from(ours)).into_iter().find(|id| !before.contains(id))
}

/// What the photo lacks of what LG gave it.
pub fn missing(all: &Value, photo: &str) -> Vec<Value> {
    let held = held(all, photo);
    let count = |name: &str| held.iter().filter(|(n, _)| n == name).count();
    if held.is_empty() { return vec![] }
    [("IP1", 4usize), ("VDEC", 2)].iter().filter_map(|(n, all)| all.checked_sub(count(n)).filter(|q| *q > 0).map(|q| json!({ "resource": n, "qty": q }))).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    const URL: &str = "http://192.168.0.9:4000/media/ab/1.mp4";
    #[test] fn only_what_fits() {
        for ok in ["1920 1080", "1080 1920", "1920 1088", "1280 720", "2048 1088", "1440 1440"] { assert!(parse(&format!("{ok} 10 20 video/mp4 {URL}"), "192.168.0.9").is_some(), "{ok}") }
        for bad in ["3840 2160", "2160 3840", "2560 1440", "1920 1200", "2049 100", "0 1080", "-1 5", "65536 65536", "1920"] { assert!(parse(&format!("{bad} 10 20 video/mp4 {URL}"), "192.168.0.9").is_none(), "{bad}") }
    }
    #[test] fn only_from_the_phone() {
        assert!(parse(&format!("1920 1080 10 20 video/mp4 {URL}"), "192.168.0.8").is_none());
        for bad in ["file:///etc/passwd", "http://192.168.0.99:4000/a", "http://192.168.0.9:4000/a\"b", "https://192.168.0.9:4000/a"] { assert!(parse(&format!("1920 1080 10 20 video/mp4 {bad}"), "192.168.0.9").is_none(), "{bad}") }
        assert!(parse(&format!("1920 1080 10 20 image/png {URL}"), "192.168.0.9").is_none());
        assert_eq!(load_call(&parse(&format!("1920 1080 10 20 video/mp4 {URL}"), "192.168.0.9").unwrap())["payload"]["option"]["transmission"]["dlnaInfo"]["contentLength"], "10");
    }
    fn list(ports: &[i64], decoders: &[i64]) -> Value {
        let r: Vec<Value> = ports.iter().map(|i| json!({ "resource": "IP1", "index": i })).chain(decoders.iter().map(|i| json!({ "resource": "VDEC", "index": i }))).chain([json!({ "resource": "IMG_DEC", "index": 0 })]).collect();
        json!([{ "id": "v", "resource": [{ "resource": "IP1", "index": 9 }] }, { "id": "p", "resource": r }])
    }
    #[test] fn photo_keeps_its_protection() {
        let give = spare(&list(&[3, 2, 1, 0], &[1, 0]), "p").unwrap();
        assert_eq!(give, vec![json!({ "resource": "IP1", "qty": 1, "index": 1 }), json!({ "resource": "IP1", "qty": 1, "index": 0 }), json!({ "resource": "VDEC", "qty": 1, "index": 0 })]);
        assert_eq!(spare(&list(&[3, 2], &[1]), "p"), Some(vec![]));
        assert_eq!(spare(&list(&[3], &[1]), "p"), None);
        assert_eq!(spare(&list(&[3, 2, 1, 0], &[1, 0]), "x"), None);
        assert_eq!(missing(&list(&[3, 2], &[1]), "p"), vec![json!({ "resource": "IP1", "qty": 2 }), json!({ "resource": "VDEC", "qty": 1 })]);
        assert!(missing(&list(&[3, 2, 1, 0], &[1, 0]), "p").is_empty() && missing(&Value::Null, "p").is_empty());
    }
    #[test] fn video_keeps_4k_away() {
        let all = list(&[3, 2], &[1]);
        assert_eq!(guard(&all, "v"), Guard::Lacks(json!({ "resource": "IP1", "qty": 1 })));
        assert_eq!((guard(&all, "p"), guard(&all, "x"), guard(&Value::Null, "p")), (Guard::Safe, Guard::Unknown, Guard::Unknown));
    }
    #[test] fn finds_a_late_video() {
        let app = "com.webos.app.photovideo";
        let all = json!([{ "id": "a", "type": "media", "currentAppId": app }, { "id": "b", "type": "photo", "currentAppId": app }, { "id": "c", "type": "media", "appId": "youtube" }, { "id": "d", "type": "media", "appId": app }]);
        assert_eq!(newcomer(&all, &["a".into()]).as_deref(), Some("d"));
        assert_eq!(newcomer(&all, &["a".into(), "d".into()]), None);
        assert_eq!(newcomer(&Value::Null, &[]), None);
    }
    #[test] fn follows_the_video() {
        let mut c = Clip::new("v".into(), "p".into(), 5);
        c.event(&json!({ "error": { "errorCode": 700 } }));
        assert_eq!(c.phase, Phase::Loading);
        c.event(&json!({ "sourceInfo": { "programInfo": [{ "duration": 12000 }] } }));
        c.event(&json!({ "loadCompleted": { "mediaId": "v" } }));
        assert_eq!(c.status(), "ready 0 12000");
        c.event(&json!({ "playing": {} }));
        c.event(&json!({ "currentTime": { "currentTime": 189 } }));
        assert_eq!(c.status(), "playing 189 12000");
        c.event(&json!({ "endOfStream": { "isForward": true } }));
        c.event(&json!({ "paused": {} }));
        assert_eq!(c.status(), "ended 12000 12000");
        c.event(&json!({ "error": { "errorCode": 202 } }));
        assert_eq!(c.phase, Phase::Failed);
    }
    #[test] fn describes_hdr_and_turned_video() {
        let mut c = Clip::new("v".into(), "p".into(), 5);
        c.event(&json!({ "videoInfo": { "width": 1920, "height": 1080, "frameRate": 60, "bitRate": 7, "hdrType": "HDR10", "rotation": 270, "pixelAspectRatio": "1:1", "scanType": "progressive", "hfr": false,
            "SEI": { "whitePointX": 5 }, "VUI": { "colorPrimaries": 9, "matrixCoeffs": 9, "transferCharacteristics": 16 } } }));
        let v = &c.picture()["video"];
        assert_eq!((v["hdrType"].as_str(), v["rotation"].as_str(), v["mediaVui"]["transferCharacteristics"].as_i64(), v["mediaSei"]["whitePointX"].as_i64(), v["mediaSei"]["whitePointY"].as_i64()), (Some("HDR10"), Some("270"), Some(16), Some(5), Some(0)));
        assert!(c.turned() && !Clip::new("v".into(), "p".into(), 5).turned());
        assert_eq!(Clip::new("v".into(), "p".into(), 5).picture()["video"]["pixelAspectRatio"]["width"], 1);
    }
}
