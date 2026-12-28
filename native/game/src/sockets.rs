//! The game's connections to its server. Each has a thread for either direction, so that they don't depend on how busy the
//! game is.

use crate::host::Host;
use async_channel::{Receiver, Sender};
use ruffle_core::socket::{ConnectionState, SocketAction, SocketHandle};
use std::io::{self, ErrorKind, Read, Write};
use std::net::{Shutdown, TcpStream, ToSocketAddrs};
use std::sync::atomic::Ordering;
use std::sync::{Arc, Weak};
use std::thread;
use std::time::Duration;

/// What the game keeps telling its server, which answers right away.
const HEARTBEAT: [u8; 8] = [0, 6, 4, 0x6C, 0, 0, 0, 0];

/// What comes sooner than this can't be the answer, since the server also has things to say on its own. In microseconds.
const MIN_LATENCY: i64 = 1_000;

/// On Windows, shutdown needn't wake a read that's already waiting. Silence isn't a reason to disconnect.
#[cfg(windows)]
pub(crate) const CHECK_INTERVAL: Duration = Duration::from_secs(1);

pub(crate) struct Socket {
    stream: TcpStream,
    receiver: Receiver<Vec<u8>>,
}

pub fn connect(
    host: Arc<Host>,
    server: String,
    port: u16,
    timeout: Duration,
    handle: SocketHandle,
    receiver: Receiver<Vec<u8>>,
    sender: Sender<SocketAction>,
) {
    let host = Arc::downgrade(&host);
    let run = move || {
        if receiver.is_closed() || Host::active(&host).is_none() {
            return;
        }
        let failed = |e: io::Error| {
            let Some(host) = Host::active(&host) else { return };
            host.app.note(&format!("can't connect to {server}:{port}: {e}"));
            let state = match e.kind() {
                ErrorKind::TimedOut => ConnectionState::TimedOut,
                _ => ConnectionState::Failed,
            };
            let _ = sender.try_send(SocketAction::Connect(handle, state));
        };
        let stream = match open(&server, port, timeout) {
            Ok(stream) => stream,
            Err(e) => return failed(e),
        };
        if receiver.is_closed() || Host::active(&host).is_none() {
            return;
        }
        let socket = Arc::new(Socket { stream, receiver });
        let writer = {
            let (host, socket) = (host.clone(), socket.clone());
            move || socket.write(&host)
        };
        if let Err(e) = thread::Builder::new().name("socket writer".into()).spawn(writer) {
            return failed(e);
        }
        {
            let Some(host) = Host::active(&host).filter(|host| !socket.receiver.is_closed() && host.add_socket(&socket)) else {
                socket.close();
                return;
            };
            host.app.note(&format!("connected to {server}:{port}"));
            host.app.on_connection_change(true);
        }
        let _ = sender.try_send(SocketAction::Connect(handle, ConnectionState::Connected));

        let reason = socket.read(&host, handle, &sender);
        socket.close();
        if let Some(host) = Host::active(&host) {
            host.app.note(&format!("connection to {server}:{port} closed: {reason}"));
            if host.remove_socket(&socket) {
                host.stats.asked_at.store(0, Ordering::Relaxed);
                host.app.on_connection_change(false);
            }
            let _ = sender.try_send(SocketAction::Close(handle));
        }
    };
    let _ = thread::Builder::new().name("socket reader".into()).spawn(run);
}

fn open(server: &str, port: u16, timeout: Duration) -> io::Result<TcpStream> {
    let mut error = io::Error::new(ErrorKind::NotFound, "unknown server");
    for address in (server, port).to_socket_addrs()? {
        match TcpStream::connect_timeout(&address, timeout.max(Duration::from_secs(1))) {
            Ok(stream) => {
                stream.set_nodelay(true)?;
                #[cfg(windows)]
                stream.set_read_timeout(Some(CHECK_INTERVAL))?;
                return Ok(stream);
            }
            Err(e) => error = e,
        }
    }
    Err(error)
}

impl Socket {
    /// Either thread can be waiting for the server, or the writer for the game.
    pub(crate) fn close(&self) {
        self.receiver.close();
        let _ = self.stream.shutdown(Shutdown::Both);
    }

    fn read(&self, host: &Weak<Host>, handle: SocketHandle, sender: &Sender<SocketAction>) -> String {
        let mut stream = &self.stream;
        let mut buffer = vec![0; 64 * 1024];
        loop {
            if self.receiver.is_closed() || host.strong_count() == 0 {
                break "by the game".to_string();
            }
            match stream.read(&mut buffer) {
                Ok(0) => break "by the server or the game".to_string(),
                Ok(length) => {
                    let Some(host) = Host::active(host) else { break "by the game".to_string() };
                    let asked_at = host.stats.asked_at.load(Ordering::Relaxed);
                    let latency = host.stats.now() - asked_at;
                    if asked_at != 0 && latency >= MIN_LATENCY {
                        host.stats.asked_at.store(0, Ordering::Relaxed);
                        host.stats.latency.store(latency, Ordering::Relaxed);
                    }
                    let _ = sender.try_send(SocketAction::Data(handle, buffer[..length].to_vec()));
                }
                Err(e) if e.kind() == ErrorKind::Interrupted => {}
                #[cfg(windows)]
                Err(e) if matches!(e.kind(), ErrorKind::TimedOut | ErrorKind::WouldBlock) => {}
                Err(e) => break e.to_string(),
            }
        }
    }

    /// Goes on until the game closes the connection. That ends the thread that reads, too.
    fn write(&self, host: &Weak<Host>) {
        let mut stream = &self.stream;
        while let Ok(data) = self.receiver.recv_blocking() {
            if data == HEARTBEAT {
                let Some(host) = Host::active(host) else { break };
                let now = host.stats.now();
                let _ = host.stats.asked_at.compare_exchange(0, now, Ordering::Relaxed, Ordering::Relaxed);
            }
            if stream.write_all(&data).is_err() {
                break;
            }
        }
        self.close();
    }
}
