//! Calls on the TV's service bus, one at a time, waiting for the answer.
use serde_json::Value;
use std::ffi::{c_char, c_int, c_ulong, c_void, CStr, CString};
use std::ptr::null_mut;
use std::time::{Duration, Instant};

type P = *mut c_void;
type Cb = unsafe extern "C" fn(P, P, P) -> bool;
type Call = unsafe extern "C" fn(P, *const c_char, *const c_char, Cb, P, *mut c_ulong, P) -> bool;
type Cancel = unsafe extern "C" fn(P, c_ulong, P) -> bool;

pub struct Bus {
    handle: P,
    context: P,
    turn: unsafe extern "C" fn(P, c_int) -> c_int,
    call: Call,
    listen: Call,
    cancel: Cancel,
    payload: unsafe extern "C" fn(P) -> *const c_char,
    clear: unsafe extern "C" fn(P) -> bool,
    free: unsafe extern "C" fn(P),
}
// Used behind a mutex only.
unsafe impl Send for Bus {}

struct Slot { payload: unsafe extern "C" fn(P) -> *const c_char, answer: Option<Value> }

unsafe extern "C" fn on_answer(_: P, message: P, slot: P) -> bool {
    let slot = &mut *(slot as *mut Slot);
    let text = (slot.payload)(message);
    slot.answer = Some(if text.is_null() { Value::Null } else { serde_json::from_slice(CStr::from_ptr(text).to_bytes()).unwrap_or(Value::Null) });
    true
}
/// Messages of a subscription, oldest first, until taken with [`Bus::news`].
pub struct Feed { token: c_ulong, inbox: *mut Inbox }
struct Inbox { payload: unsafe extern "C" fn(P) -> *const c_char, news: Vec<Value> }
// Used behind the same mutex as the bus.
unsafe impl Send for Feed {}

unsafe extern "C" fn on_news(_: P, message: P, inbox: P) -> bool {
    let inbox = &mut *(inbox as *mut Inbox);
    let text = (inbox.payload)(message);
    if !text.is_null() { if let Ok(v) = serde_json::from_slice(CStr::from_ptr(text).to_bytes()) { inbox.news.push(v) } }
    true
}
unsafe extern "C" fn ignore(_: P, _: P, _: P) -> bool { true }

unsafe fn symbol<T: Copy>(lib: P, name: &str) -> Result<T, String> {
    let c = CString::new(name).unwrap();
    let s = libc::dlsym(lib, c.as_ptr());
    if s.is_null() { return Err(format!("no {name}")) }
    Ok(std::mem::transmute_copy(&s))
}
unsafe fn library(name: &str) -> Result<P, String> {
    let c = CString::new(name).unwrap();
    let l = libc::dlopen(c.as_ptr(), libc::RTLD_NOW | libc::RTLD_GLOBAL);
    if l.is_null() { Err(format!("no {name}")) } else { Ok(l) }
}

impl Bus {
    /// `name` has to be allowed for this program's path (see tv/install.sh).
    pub fn open(name: &str) -> Result<Bus, String> {
        unsafe {
            let g = library("libglib-2.0.so.0")?;
            let ls = library("libluna-service2.so.3")?;
            let context_new: unsafe extern "C" fn() -> P = symbol(g, "g_main_context_new")?;
            let register: unsafe extern "C" fn(*const c_char, *mut P, P) -> bool = symbol(ls, "LSRegister")?;
            let attach: unsafe extern "C" fn(P, P, P) -> bool = symbol(ls, "LSGmainContextAttach")?;
            let mut bus = Bus {
                handle: null_mut(), context: context_new(),
                turn: symbol(g, "g_main_context_iteration")?, call: symbol(ls, "LSCallOneReply")?, listen: symbol(ls, "LSCall")?, cancel: symbol(ls, "LSCallCancel")?,
                payload: symbol(ls, "LSMessageGetPayload")?, clear: symbol(ls, "LSErrorInit")?, free: symbol(ls, "LSErrorFree")?,
            };
            let mut e = [0usize; 16];
            let ep = e.as_mut_ptr() as P;
            (bus.clear)(ep);
            let name = CString::new(name).map_err(|e| e.to_string())?;
            if !register(name.as_ptr(), &mut bus.handle, ep) || !attach(bus.handle, bus.context, ep) {
                let t = e[1] as *const c_char;
                return Err(if t.is_null() { "register".into() } else { CStr::from_ptr(t).to_string_lossy().into_owned() });
            }
            Ok(bus)
        }
    }

    fn start(&self, call: Call, uri: &str, arg: &Value, f: Cb, data: P) -> Option<c_ulong> {
        let (u, a) = (CString::new(uri).ok()?, CString::new(arg.to_string()).ok()?);
        let mut e = [0usize; 16];
        let ep = e.as_mut_ptr() as P;
        let mut token: c_ulong = 0;
        unsafe {
            (self.clear)(ep);
            if call(self.handle, u.as_ptr(), a.as_ptr(), f, data, &mut token, ep) { return Some(token) }
            (self.free)(ep);
        }
        None
    }

    /// Sends without waiting; the bus keeps the order towards one service.
    pub fn send(&self, uri: &str, arg: Value) { self.start(self.call, uri, &arg, ignore, null_mut()); }

    /// Sends what is waiting and handles answers until `end`.
    pub fn run_until(&self, end: Instant) {
        while Instant::now() < end { unsafe { if (self.turn)(self.context, 0) == 0 { libc::usleep(200); } } }
    }

    /// Subscribes; ends with [`Bus::hush`].
    pub fn hear(&self, uri: &str, arg: Value) -> Option<Feed> {
        let inbox = Box::into_raw(Box::new(Inbox { payload: self.payload, news: Vec::new() }));
        match self.start(self.listen, uri, &arg, on_news, inbox as P) {
            Some(token) => Some(Feed { token, inbox }),
            None => { drop(unsafe { Box::from_raw(inbox) }); None }
        }
    }

    pub fn news(&self, feed: &Feed) -> Vec<Value> {
        // Bounded: a chatty service must not keep us here.
        unsafe { for _ in 0..500 { if (self.turn)(self.context, 0) == 0 { break } } std::mem::take(&mut (*feed.inbox).news) }
    }

    pub fn hush(&self, feed: Feed) {
        let mut e = [0usize; 16];
        // After this the bus no longer touches the inbox.
        unsafe { (self.clear)(e.as_mut_ptr() as P); (self.cancel)(self.handle, feed.token, e.as_mut_ptr() as P); drop(Box::from_raw(feed.inbox)) }
    }

    pub fn ask(&self, uri: &str, arg: Value, wait: Duration) -> Option<Value> {
        let mut slot = Slot { payload: self.payload, answer: None };
        // The callback writes through this pointer, so read through it too.
        let shared: *mut Slot = &mut slot;
        let token = self.start(self.call, uri, &arg, on_answer, shared as P)?;
        let end = Instant::now() + wait;
        while unsafe { (*shared).answer.is_none() } {
            if Instant::now() > end {
                // After this the bus no longer touches `slot`.
                let mut e = [0usize; 16];
                unsafe { (self.clear)(e.as_mut_ptr() as P); (self.cancel)(self.handle, token, e.as_mut_ptr() as P); }
                return None;
            }
            unsafe { if (self.turn)(self.context, 0) == 0 { libc::usleep(1000); } }
        }
        unsafe { (*shared).answer.take() }
    }
}
