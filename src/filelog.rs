//! Persistent diagnostic log: `%APPDATA%\VirtuaMouse\logs\virtuamouse.log`.
//!
//! The service sends every line through a channel to one writer thread, so writing to disk
//! never happens on a connection thread or under the state lock. The file rotates at 1 MB and
//! keeps the three previous files (`virtuamouse.1.log` newest ... `virtuamouse.3.log` oldest).

use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::mpsc::{self, Receiver, Sender, SyncSender};
use std::thread;
use std::time::Duration;

pub const LOG_FILE: &str = "virtuamouse.log";
/// Rotate when the file would grow past this.
pub const MAX_BYTES: u64 = 1024 * 1024;
/// Rotated files kept next to the current one.
pub const KEEP: usize = 3;

/// The writer: one open file, rotated by size.
pub struct FileLog {
    path: PathBuf,
    file: Option<File>,
    size: u64,
    max_bytes: u64,
    keep: usize,
}

impl FileLog {
    pub fn new(path: PathBuf, max_bytes: u64, keep: usize) -> Self {
        FileLog { path, file: None, size: 0, max_bytes, keep }
    }

    /// Path of rotated file number `n` (1 = newest).
    fn rotated(&self, n: usize) -> PathBuf {
        let stem = self.path.file_stem().and_then(|s| s.to_str()).unwrap_or("virtuamouse");
        let ext = self.path.extension().and_then(|s| s.to_str()).unwrap_or("log");
        self.path.with_file_name(format!("{stem}.{n}.{ext}"))
    }

    fn open(&mut self) -> bool {
        if self.file.is_some() {
            return true;
        }
        if let Some(dir) = self.path.parent() {
            let _ = fs::create_dir_all(dir);
        }
        match OpenOptions::new().create(true).append(true).open(&self.path) {
            Ok(f) => {
                self.size = f.metadata().map(|m| m.len()).unwrap_or(0);
                self.file = Some(f);
                true
            }
            Err(_) => false,
        }
    }

    /// current -> .1 -> .2 -> .3, the oldest is deleted.
    fn rotate(&mut self) {
        self.file = None;
        if self.keep == 0 {
            let _ = fs::remove_file(&self.path);
        } else {
            let _ = fs::remove_file(self.rotated(self.keep));
            for n in (1..self.keep).rev() {
                let _ = fs::rename(self.rotated(n), self.rotated(n + 1));
            }
            let _ = fs::rename(&self.path, self.rotated(1));
        }
        self.size = 0;
    }

    /// Append one line (CRLF, so Notepad shows it properly). Never panics and never fails the
    /// caller: a log that cannot be written is simply skipped, the next line tries again.
    pub fn write_line(&mut self, line: &str) {
        let mut text = String::with_capacity(line.len() + 2);
        text.push_str(&line.replace(['\r', '\n'], " "));
        text.push_str("\r\n");
        if !self.open() {
            return;
        }
        if self.size > 0 && self.size + text.len() as u64 > self.max_bytes {
            self.rotate();
            if !self.open() {
                return;
            }
        }
        if let Some(f) = self.file.as_mut() {
            match f.write_all(text.as_bytes()) {
                Ok(()) => self.size += text.len() as u64,
                Err(_) => self.file = None, // reopened by the next line
            }
        }
    }
}

enum Msg {
    Line(String),
    Flush(Sender<()>),
}

/// Handle used by the service: cheap to clone, never blocks.
#[derive(Clone)]
pub struct LogSink {
    tx: SyncSender<Msg>,
    dir: PathBuf,
}

impl LogSink {
    /// Start the writer thread for `dir`\virtuamouse.log.
    pub fn start(dir: PathBuf) -> Option<LogSink> {
        Self::start_with(dir, MAX_BYTES, KEEP)
    }

    pub fn start_with(dir: PathBuf, max_bytes: u64, keep: usize) -> Option<LogSink> {
        // Bounded: a stalled disk drops log lines instead of growing the queue for ever.
        let (tx, rx) = mpsc::sync_channel(1024);
        let log = FileLog::new(dir.join(LOG_FILE), max_bytes, keep);
        thread::Builder::new()
            .name("vm-log".into())
            .spawn(move || writer(rx, log))
            .ok()?;
        Some(LogSink { tx, dir })
    }

    pub fn dir(&self) -> &Path {
        &self.dir
    }

    /// Queue one complete line (timestamp included). Dropped when the writer is 1024 lines behind,
    /// so the input path never waits for the disk.
    pub fn line(&self, text: String) {
        let _ = self.tx.try_send(Msg::Line(text));
    }

    /// Wait (at most `timeout`) until everything queued so far is on disk.
    pub fn flush(&self, timeout: Duration) {
        let (ack_tx, ack_rx) = mpsc::channel();
        if self.tx.send(Msg::Flush(ack_tx)).is_ok() {
            let _ = ack_rx.recv_timeout(timeout);
        }
    }
}

fn writer(rx: Receiver<Msg>, mut log: FileLog) {
    for msg in rx {
        match msg {
            Msg::Line(l) => log.write_line(&l),
            Msg::Flush(ack) => {
                let _ = ack.send(());
            }
        }
    }
}

/// `%APPDATA%\VirtuaMouse\logs`, or the temp folder when there is no APPDATA.
pub fn default_dir() -> PathBuf {
    let base = std::env::var_os("APPDATA")
        .map(PathBuf::from)
        .unwrap_or_else(std::env::temp_dir);
    base.join("VirtuaMouse").join("logs")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir()
            .join(format!("vm-filelog-test-{}-{tag}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        dir
    }

    #[test]
    fn rotates_at_the_limit_and_keeps_only_three_old_files() {
        let dir = temp_dir("rotate");
        let sink = LogSink::start_with(dir.clone(), 200, 3).unwrap();
        // Each line is 50 bytes + CRLF: 3 lines fit, the 4th rotates.
        for i in 0..40 {
            sink.line(format!("{i:02} {}", "x".repeat(47)));
        }
        sink.flush(Duration::from_secs(5));
        assert!(dir.join("virtuamouse.log").exists());
        for n in 1..=3 {
            assert!(dir.join(format!("virtuamouse.{n}.log")).exists(), "rotated file {n}");
        }
        assert!(!dir.join("virtuamouse.4.log").exists(), "only three old files are kept");
        for entry in fs::read_dir(&dir).unwrap() {
            let len = entry.unwrap().metadata().unwrap().len();
            assert!(len <= 200, "no file grows past the limit ({len})");
        }
        // The newest line is in the current file, the oldest ones are gone.
        let current = fs::read_to_string(dir.join("virtuamouse.log")).unwrap();
        assert!(current.contains("39 x"));
        let all: String = ["virtuamouse.log", "virtuamouse.1.log", "virtuamouse.2.log", "virtuamouse.3.log"]
            .iter()
            .map(|f| fs::read_to_string(dir.join(f)).unwrap())
            .collect();
        assert!(!all.contains("00 x"), "the oldest line was dropped with the oldest file");
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn appends_across_restarts_and_flattens_newlines() {
        let dir = temp_dir("append");
        {
            let sink = LogSink::start_with(dir.clone(), MAX_BYTES, KEEP).unwrap();
            sink.line("first".into());
            sink.flush(Duration::from_secs(5));
        }
        let sink = LogSink::start_with(dir.clone(), MAX_BYTES, KEEP).unwrap();
        sink.line("second\nline".into());
        sink.flush(Duration::from_secs(5));
        let text = fs::read_to_string(dir.join(LOG_FILE)).unwrap();
        assert_eq!(text, "first\r\nsecond line\r\n");
        let _ = fs::remove_dir_all(&dir);
    }
}
