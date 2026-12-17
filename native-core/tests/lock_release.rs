#![cfg(target_os = "linux")]
// Compile the exact production modules in this test crate so pub(crate) uuid
// remains crate-local. Do not re-export external-crate private implementation.
#[allow(dead_code)]
#[path = "../src/protocol.rs"]
mod protocol;
#[allow(dead_code)]
#[path = "../src/rules.rs"]
mod rules;
#[allow(dead_code)]
#[path = "../src/store.rs"]
mod store;
use store::OwnedLock;
use std::{fs::{self, File, OpenOptions}, io, os::fd::AsRawFd, path::PathBuf,
    sync::atomic::{AtomicU64, Ordering}, time::{Duration, Instant}};

static NEXT: AtomicU64 = AtomicU64::new(0);
struct Temp(PathBuf);
impl Temp {
    fn new() -> Self {
        let p = std::env::temp_dir().join(format!("hosts-lock-{}-{}", std::process::id(), NEXT.fetch_add(1, Ordering::Relaxed)));
        fs::create_dir(&p).unwrap(); Self(p)
    }
    fn file(&self) -> File { OpenOptions::new().read(true).write(true).create(true).truncate(false).open(self.0.join("lock")).unwrap() }
    fn lock(&self) -> OwnedLock { OwnedLock::acquire(self.file()).unwrap() }
    fn busy(&self) -> bool { matches!(OwnedLock::acquire(self.file()), Err(e) if e.kind() == io::ErrorKind::WouldBlock) }
}
impl Drop for Temp { fn drop(&mut self) { let _ = fs::remove_dir_all(&self.0); } }

#[repr(C)]
struct PollFd { fd: i32, events: i16, revents: i16 }
unsafe extern "C" {
    fn fork() -> i32;
    fn pipe(fds: *mut i32) -> i32;
    fn read(fd: i32, buf: *mut u8, len: usize) -> isize;
    fn write(fd: i32, buf: *const u8, len: usize) -> isize;
    fn close(fd: i32) -> i32;
    fn poll(fds: *mut PollFd, count: usize, timeout: i32) -> i32;
    fn flock(fd: i32, op: i32) -> i32;
    fn kill(pid: i32, sig: i32) -> i32;
    fn waitpid(pid: i32, status: *mut i32, options: i32) -> i32;
    fn _exit(status: i32) -> !;
}

struct Child { pid: i32, ack: i32, command: i32, reaped: bool }
impl Child {
    fn start(child_release: Option<&OwnedLock>) -> io::Result<Self> {
        let mut ack = [-1; 2]; let mut command = [-1; 2];
        // SAFETY: valid two-int arrays; pipe initializes owned descriptors.
        if unsafe { pipe(ack.as_mut_ptr()) } != 0 { return Err(io::Error::last_os_error()); }
        // SAFETY: same; close the first pair on partial initialization failure.
        if unsafe { pipe(command.as_mut_ptr()) } != 0 {
            let e = io::Error::last_os_error();
            unsafe { close(ack[0]); close(ack[1]); } return Err(e);
        }
        // SAFETY: child branch below uses only async-signal-safe calls, borrowed
        // PID-gated release (which returns before flock), stack bytes, and _exit.
        let pid = unsafe { fork() };
        if pid == 0 {
            unsafe {
                close(ack[0]); close(command[1]);
                if let Some(guard) = child_release { guard.release_owner_lock(); }
                let byte = 1u8;
                if write(ack[1], &byte, 1) != 1 { _exit(91); }
                let mut input = 0u8;
                if read(command[0], &mut input, 1) != 1 { _exit(92); }
                // No general Rust destructors run on inherited objects.
                _exit(0);
            }
        }
        if pid < 0 {
            let e = io::Error::last_os_error();
            // SAFETY: all four initialized pipe descriptors belong to this process.
            unsafe { close(ack[0]); close(ack[1]); close(command[0]); close(command[1]); }
            return Err(e);
        }
        // SAFETY: parent closes only its unused pipe ends.
        unsafe { close(ack[1]); close(command[0]); }
        Ok(Self { pid, ack: ack[0], command: command[1], reaped: false })
    }
    fn ready(&self) -> bool {
        let deadline = Instant::now() + Duration::from_secs(5);
        while Instant::now() < deadline {
            let mut p = PollFd { fd: self.ack, events: 1, revents: 0 };
            // SAFETY: one initialized pollfd; bounded poll, then one-byte read
            // only when readable (POLLHUP/ERR alone never enters read).
            let n = unsafe { poll(&mut p, 1, 50) };
            if n > 0 {
                if p.revents & 1 == 0 { return false; }
                let mut b = 0u8;
                return unsafe { read(self.ack, &mut b, 1) } == 1 && b == 1;
            }
            if n < 0 && io::Error::last_os_error().kind() != io::ErrorKind::Interrupted { return false; }
        }
        false
    }
    fn reap(&mut self) -> bool {
        let deadline = Instant::now() + Duration::from_secs(5);
        while Instant::now() < deadline {
            let mut status = 0;
            // SAFETY: pid is this unreaped child; WNOHANG never blocks.
            let n = unsafe { waitpid(self.pid, &mut status, 1) };
            if n == self.pid { self.reaped = true; return true; }
            if n < 0 && io::Error::last_os_error().kind() != io::ErrorKind::Interrupted { return false; }
            std::thread::sleep(Duration::from_millis(1));
        }
        false
    }
    fn alive(&mut self) -> bool {
        let mut status = 0;
        // SAFETY: only this parent owns/reaps this PID; never block here.
        let n = unsafe { waitpid(self.pid, &mut status, 1) };
        if n == self.pid { self.reaped = true; }
        n == 0
    }
    fn finish(&mut self) -> bool {
        if self.reaped { return false; }
        // Child is deliberately held at its barrier; terminate instead of
        // writing to a possibly closed pipe (which could generate SIGPIPE).
        // SAFETY: unreaped child PID cannot be recycled yet; SIGKILL=9.
        unsafe { kill(self.pid, 9); }
        self.reap()
    }
}
impl Drop for Child {
    fn drop(&mut self) {
        if !self.reaped { let _ = self.finish(); }
        // SAFETY: parent owns these remaining pipe ends; close once.
        unsafe { close(self.ack); close(self.command); }
    }
}

fn close_only_baseline_retains_shared_ofd_lock() {
    let t = Temp::new(); let file = t.file();
    // SAFETY: live independent file descriptor; LOCK_EX|LOCK_NB=6.
    assert_eq!(unsafe { flock(file.as_raw_fd(), 6) }, 0);
    let mut child = Child::start(None).unwrap();
    assert!(child.ready(), "child barrier timeout");
    drop(file);
    assert!(t.busy(), "close-only baseline must stay locked while child holds OFD");
    assert!(child.alive(), "child must still hold inherited descriptor");
    assert!(child.finish(), "child reap timeout");
    drop(t.lock());
}

fn owner_drop_releases_while_child_keeps_shared_fd() {
    let t = Temp::new(); let guard = t.lock();
    let mut child = Child::start(None).unwrap();
    assert!(child.ready(), "child barrier timeout");
    assert!(t.busy());
    drop(guard);
    drop(t.lock()); // child still blocked: old close-only implementation fails here
    assert!(child.alive(), "success must precede child exit/descriptor close");
    assert!(child.finish(), "child reap timeout");
}

fn inherited_child_release_does_not_unlock_parent() {
    let t = Temp::new(); let guard = t.lock();
    let mut child = Child::start(Some(&guard)).unwrap();
    assert!(child.ready(), "child release barrier timeout");
    assert!(t.busy(), "child release must not unlock creator's transaction");
    assert!(child.alive(), "child release path must have returned normally");
    drop(guard); drop(t.lock());
    assert!(child.finish(), "child reap timeout");
}

#[test]
fn deterministic_fork_barriers() {
    // One test keeps these fork cases sequential even under default libtest
    // parallelism: unrelated fork children must not inherit a baseline's OFD.
    close_only_baseline_retains_shared_ofd_lock();
    owner_drop_releases_while_child_keeps_shared_fd();
    inherited_child_release_does_not_unlock_parent();
}

#[test]
fn ordinary_early_return_and_unwind_release() {
    let t = Temp::new();
    { let _guard = t.lock(); assert!(t.busy()); }
    drop(t.lock());
    fn early(t: &Temp) -> Result<(), ()> { let _guard = t.lock(); Err(()) }
    assert!(early(&t).is_err()); drop(t.lock());
    let result = std::panic::catch_unwind(|| { let _guard = t.lock(); panic!("synthetic unwind"); });
    assert!(result.is_err()); drop(t.lock());
}
