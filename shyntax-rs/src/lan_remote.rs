//! Pure-std HTTP LAN Remote Control server for controlling SHYNTAX AUDIO from Android / mobile browser.
//! Zero external dependencies; serves a sleek Black Ice Blue mobile remote UI and JSON API on local Wi-Fi.

use std::io::{Read, Write};
use std::net::{TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread;
use std::time::Duration;

#[derive(Clone, Debug, Default)]
pub struct RemoteSnapshot {
    pub title: String,
    pub artist: String,
    pub format: String,
    pub playing: bool,
    pub position_secs: f64,
    pub duration_secs: f64,
    pub volume: f32,
    pub preset: String,
    pub eq_enabled: bool,
    pub queue_len: usize,
}

#[derive(Clone, Debug, PartialEq)]
pub enum RemoteCommand {
    TogglePlay,
    Next,
    Prev,
    SetVolume(f32),
    Seek(f64),
    SelectPreset(String),
    ToggleEq,
}

pub struct LanRemoteServer {
    stop: Arc<AtomicBool>,
    pub port: u16,
    pub local_url: String,
    snapshot: Arc<Mutex<RemoteSnapshot>>,
    rx: mpsc::Receiver<RemoteCommand>,
}

impl LanRemoteServer {
    pub fn start(port: u16) -> Result<Self, String> {
        let addr = format!("0.0.0.0:{port}");
        let listener =
            TcpListener::bind(&addr).map_err(|e| format!("Gagal membuka port {port}: {e}"))?;
        listener
            .set_nonblocking(true)
            .map_err(|e| format!("Gagal set nonblocking: {e}"))?;
        let bound_port = listener.local_addr().map(|a| a.port()).unwrap_or(port);
        let ip = detect_lan_ip().unwrap_or_else(|| "127.0.0.1".to_string());
        let local_url = format!("http://{ip}:{bound_port}");

        let stop = Arc::new(AtomicBool::new(false));
        let stop_bg = Arc::clone(&stop);
        let snapshot = Arc::new(Mutex::new(RemoteSnapshot::default()));
        let snap_bg = Arc::clone(&snapshot);
        let (tx, rx) = mpsc::channel::<RemoteCommand>();

        thread::spawn(move || {
            while !stop_bg.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((stream, _)) => {
                        let snap = snap_bg.lock().unwrap().clone();
                        handle_client(stream, &snap, &tx);
                    }
                    Err(err) if err.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(35));
                    }
                    Err(_) => {
                        thread::sleep(Duration::from_millis(80));
                    }
                }
            }
        });

        Ok(Self {
            stop,
            port: bound_port,
            local_url,
            snapshot,
            rx,
        })
    }

    pub fn update_snapshot(&self, snap: RemoteSnapshot) {
        if let Ok(mut guard) = self.snapshot.lock() {
            *guard = snap;
        }
    }

    pub fn poll_commands(&self) -> Vec<RemoteCommand> {
        let mut cmds = Vec::new();
        while let Ok(cmd) = self.rx.try_recv() {
            cmds.push(cmd);
        }
        cmds
    }
}

impl Drop for LanRemoteServer {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
    }
}

pub fn detect_lan_ip() -> Option<String> {
    let sock = UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("8.8.8.8:80").ok()?;
    let addr = sock.local_addr().ok()?;
    Some(addr.ip().to_string())
}

fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => {}
            c => out.push(c),
        }
    }
    out
}

fn snapshot_to_json(s: &RemoteSnapshot) -> String {
    format!(
        "{{\"title\":\"{}\",\"artist\":\"{}\",\"format\":\"{}\",\"playing\":{},\"position\":{:.2},\"duration\":{:.2},\"volume\":{:.3},\"preset\":\"{}\",\"eq_enabled\":{},\"queue_len\":{}}}",
        json_escape(&s.title),
        json_escape(&s.artist),
        json_escape(&s.format),
        s.playing,
        s.position_secs,
        s.duration_secs,
        s.volume,
        json_escape(&s.preset),
        s.eq_enabled,
        s.queue_len
    )
}

fn parse_query_val<'a>(query: &'a str, key: &str) -> Option<&'a str> {
    for pair in query.split('&') {
        if let Some((k, v)) = pair.split_once('=') {
            if k == key {
                return Some(v);
            }
        }
    }
    None
}

fn url_decode_simple(raw: &str) -> String {
    raw.replace("%20", " ").replace('+', " ")
}

fn handle_client(mut stream: TcpStream, snap: &RemoteSnapshot, tx: &mpsc::Sender<RemoteCommand>) {
    let _ = stream.set_read_timeout(Some(Duration::from_millis(500)));
    let mut buf = [0u8; 2048];
    let Ok(n) = stream.read(&mut buf) else {
        return;
    };
    if n == 0 {
        return;
    }
    let req = String::from_utf8_lossy(&buf[..n]);
    let first_line = req.lines().next().unwrap_or("");
    let target = first_line.split_whitespace().nth(1).unwrap_or("/");
    let (path, query) = target.split_once('?').unwrap_or((target, ""));

    let (status, content_type, body) = match path {
        "/" => ("200 OK", "text/html; charset=utf-8", REMOTE_HTML.to_string()),
        "/api/status" => ("200 OK", "application/json", snapshot_to_json(snap)),
        "/api/toggle" => {
            let _ = tx.send(RemoteCommand::TogglePlay);
            ("200 OK", "application/json", "{\"ok\":true}".to_string())
        }
        "/api/next" => {
            let _ = tx.send(RemoteCommand::Next);
            ("200 OK", "application/json", "{\"ok\":true}".to_string())
        }
        "/api/prev" => {
            let _ = tx.send(RemoteCommand::Prev);
            ("200 OK", "application/json", "{\"ok\":true}".to_string())
        }
        "/api/eq_toggle" => {
            let _ = tx.send(RemoteCommand::ToggleEq);
            ("200 OK", "application/json", "{\"ok\":true}".to_string())
        }
        "/api/volume" => {
            if let Some(v) = parse_query_val(query, "v").and_then(|s| s.parse::<f32>().ok()) {
                let _ = tx.send(RemoteCommand::SetVolume(v.clamp(0.0, 1.0)));
            }
            ("200 OK", "application/json", "{\"ok\":true}".to_string())
        }
        "/api/seek" => {
            if let Some(s) = parse_query_val(query, "s").and_then(|s| s.parse::<f64>().ok()) {
                let _ = tx.send(RemoteCommand::Seek(s.max(0.0)));
            }
            ("200 OK", "application/json", "{\"ok\":true}".to_string())
        }
        "/api/preset" => {
            if let Some(name) = parse_query_val(query, "name") {
                let _ = tx.send(RemoteCommand::SelectPreset(url_decode_simple(name)));
            }
            ("200 OK", "application/json", "{\"ok\":true}".to_string())
        }
        _ => ("404 Not Found", "text/plain", "Not Found".to_string()),
    };

    let response = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    let _ = stream.write_all(response.as_bytes());
}

const REMOTE_HTML: &str = r#"<!doctype html>
<html lang="id">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>SHYNTAX AUDIO Remote</title>
<style>
  body{margin:0;background:#040A14;color:#fff;font-family:system-ui,sans-serif;display:flex;justify-content:center;padding:18px}
  .card{width:100%;max-width:420px;background:#0C1A2C;border:1px solid rgba(98,217,255,.35);border-radius:18px;padding:20px;box-shadow:0 0 28px rgba(98,217,255,.12)}
  .brand{color:#62D9FF;font-weight:800;letter-spacing:1.2px;font-size:13px;margin-bottom:14px}
  .title{font-size:20px;font-weight:700;margin:4px 0}
  .sub{color:#8EA8C2;font-size:13px;margin-bottom:16px}
  .row{display:flex;gap:10px;justify-content:center;align-items:center;margin:14px 0;flex-wrap:wrap}
  button{background:#11243B;color:#fff;border:1px solid rgba(98,217,255,.35);border-radius:12px;padding:10px 16px;font-size:15px;font-weight:600;cursor:pointer}
  button.orb{background:#62D9FF;color:#03101C;border:none;border-radius:999px;width:62px;height:62px;font-size:22px;box-shadow:0 0 20px rgba(98,217,255,.45)}
  button.pill{font-size:12px;padding:7px 12px}
  input[type=range]{width:100%;accent-color:#62D9FF}
  .lbl{display:flex;justify-content:space-between;color:#8EA8C2;font-size:12px}
</style>
</head>
<body>
<div class="card">
  <div class="brand">SHYNTAX AUDIO • LAN REMOTE</div>
  <div id="title" class="title">Menghubungkan…</div>
  <div id="sub" class="sub">—</div>
  <input id="seek" type="range" min="0" max="100" value="0" onchange="cmd('/api/seek?s='+this.value)">
  <div class="lbl"><span id="pos">00:00</span><span id="dur">00:00</span></div>
  <div class="row">
    <button onclick="cmd('/api/prev')">⏮</button>
    <button id="play" class="orb" onclick="cmd('/api/toggle')">▶</button>
    <button onclick="cmd('/api/next')">⏭</button>
  </div>
  <div class="lbl"><span>Volume</span><span id="volTxt">85%</span></div>
  <input id="vol" type="range" min="0" max="100" value="85" oninput="cmd('/api/volume?v='+(this.value/100))">
  <div class="row">
    <button id="eqBtn" class="pill" onclick="cmd('/api/eq_toggle')">EQ</button>
    <button class="pill" onclick="cmd('/api/preset?name=Flat')">Flat</button>
    <button class="pill" onclick="cmd('/api/preset?name=Bass%20Boost')">Bass Boost</button>
    <button class="pill" onclick="cmd('/api/preset?name=Vocal')">Vocal</button>
    <button class="pill" onclick="cmd('/api/preset?name=Electronic')">Electronic</button>
    <button class="pill" onclick="cmd('/api/preset?name=Acoustic')">Acoustic</button>
  </div>
</div>
<script>
const fmt=s=>{s=Math.max(0,Math.floor(s||0));return String(Math.floor(s/60)).padStart(2,'0')+':'+String(s%60).padStart(2,'0')};
async function cmd(u){await fetch(u);poll()}
async function poll(){
  try{
    const r=await fetch('/api/status');const d=await r.json();
    document.getElementById('title').textContent=d.title||'Belum ada lagu';
    document.getElementById('sub').textContent=(d.artist||d.format||'Siap')+' • Preset: '+d.preset;
    document.getElementById('play').textContent=d.playing?'⏸':'▶';
    document.getElementById('eqBtn').textContent=d.eq_enabled?'EQ: AKTIF':'EQ: MATI';
    const sk=document.getElementById('seek');sk.max=Math.max(1,Math.floor(d.duration||1));sk.value=Math.floor(d.position||0);
    document.getElementById('pos').textContent=fmt(d.position);
    document.getElementById('dur').textContent=fmt(d.duration);
    const vp=Math.round((d.volume||0)*100);
    document.getElementById('vol').value=vp;document.getElementById('volTxt').textContent=vp+'%';
  }catch(_){}
}
poll();setInterval(poll,1000);
</script>
</body>
</html>"#;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lan_remote_serves_status_and_receives_commands_over_tcp() {
        let server = LanRemoteServer::start(0).expect("ephemeral LAN remote should bind");
        server.update_snapshot(RemoteSnapshot {
            title: "Midnight Blue".to_string(),
            artist: "Shyntax".to_string(),
            format: "FLAC".to_string(),
            playing: true,
            position_secs: 42.0,
            duration_secs: 180.0,
            volume: 0.75,
            preset: "Acoustic".to_string(),
            eq_enabled: true,
            queue_len: 2,
        });

        let addr = format!("127.0.0.1:{}", server.port);

        // Fetch /api/status
        let mut s1 = TcpStream::connect(&addr).unwrap();
        s1.write_all(b"GET /api/status HTTP/1.1\r\nHost: localhost\r\n\r\n")
            .unwrap();
        let mut resp = String::new();
        s1.read_to_string(&mut resp).unwrap();
        assert!(resp.contains("\"title\":\"Midnight Blue\""));
        assert!(resp.contains("\"preset\":\"Acoustic\""));

        // Send /api/toggle and /api/preset?name=Bass%20Boost
        for req in [
            "GET /api/toggle HTTP/1.1\r\nHost: localhost\r\n\r\n",
            "GET /api/preset?name=Bass%20Boost HTTP/1.1\r\nHost: localhost\r\n\r\n",
        ] {
            let mut s = TcpStream::connect(&addr).unwrap();
            s.write_all(req.as_bytes()).unwrap();
            let mut r = String::new();
            let _ = s.read_to_string(&mut r);
        }

        let cmds = server.poll_commands();
        assert!(cmds.contains(&RemoteCommand::TogglePlay));
        assert!(cmds.contains(&RemoteCommand::SelectPreset("Bass Boost".to_string())));
    }
}
