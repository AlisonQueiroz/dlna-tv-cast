//! Notices when the TV has left the screen black after a switch. Its driver ignores the call to show
//! the picture while it is still setting up, and writes to the kernel log when the picture appears.
use std::fs::File;
use std::io::{ErrorKind, Read, Seek, SeekFrom};
use std::os::unix::fs::OpenOptionsExt;
use std::time::{Duration, Instant};

const PATIENCE: Duration = Duration::from_millis(600);

pub struct Dark { log: File, pub context: String, asked: Instant, tries: u32 }

#[derive(PartialEq, Debug)]
pub enum Now { Waiting, Seen, AskAgain }

impl Dark {
    /// To be called before the switch; None when the log cannot be read.
    pub fn start(context: &str) -> Option<Dark> {
        let mut log = std::fs::OpenOptions::new().read(true).custom_flags(libc::O_NONBLOCK).open("/dev/kmsg").ok()?;
        log.seek(SeekFrom::End(0)).ok()?;
        Some(Dark { log, context: context.into(), asked: Instant::now(), tries: 0 })
    }

    /// The call to show the picture has just been sent.
    pub fn asked(&mut self) { self.asked = Instant::now() }

    pub fn look(&mut self) -> Now {
        let mut line = [0u8; 8192];
        let mut seen = false;
        // One message per read. A broken pipe means that some were lost, the next read goes on.
        for _ in 0..20_000 {
            match self.log.read(&mut line) {
                Ok(0) => break,
                Ok(n) => if let Some(shown) = shows(&line[..n]) { seen = shown },
                Err(e) if matches!(e.kind(), ErrorKind::BrokenPipe | ErrorKind::Interrupted) => {}
                Err(_) => break,
            }
        }
        if seen { return Now::Seen }
        if self.asked.elapsed() < PATIENCE { return Now::Waiting }
        self.tries += 1;
        self.asked();
        if self.tries > 3 { Now::Seen } else { Now::AskAgain }
    }
}

/// Whether the message says that the picture appears or goes.
fn shows(line: &[u8]) -> Option<bool> {
    let has = |t: &str| line.windows(t.len()).any(|w| w == t.as_bytes());
    if has("Disable Main ForceBG") { Some(true) } else if has("Enable Main ForceBG") { Some(false) } else { None }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test] fn reads_the_driver() {
        assert_eq!(shows(b"4,1,2,-;[VBE] ####RTK Disable Main ForceBG (90K=196661134)!!!####\n"), Some(true));
        assert_eq!(shows(b"4,1,2,-;[VBE] ####RTK Enable Main ForceBG(Black screen)!!!####\n"), Some(false));
        assert_eq!(shows(b"else"), None);
    }
}
