// docs/FEATURES.md: 소리 캡처
use crate::audio::{AudioChunk, AudioTx};
use libpulse_binding::context::{Context, FlagSet as ContextFlagSet, State as ContextState};
use libpulse_binding::def::BufferAttr;
use libpulse_binding::mainloop::standard::{IterateResult, Mainloop};
use libpulse_binding::sample::{Format, Spec};
use libpulse_binding::stream::{FlagSet as StreamFlagSet, PeekResult, State as StreamState, Stream};
use libpulse_binding::time::MicroSeconds;
use std::cell::RefCell;
use std::rc::Rc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc};

const SAMPLE_RATE: u32 = 48000;
const CHANNELS: u16 = 2;
const CHUNK_FRAMES: usize = SAMPLE_RATE as usize / 50;
const CHUNK_BYTES: usize = CHUNK_FRAMES * CHANNELS as usize * 4;
const POLL_TIMEOUT: MicroSeconds = MicroSeconds(50_000);

pub struct Capture {
    running: Arc<AtomicBool>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl Drop for Capture {
    fn drop(&mut self) {
        self.running.store(false, Ordering::Relaxed);
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

pub fn start(tx: AudioTx) -> Result<Capture, String> {
    let output = std::process::Command::new("pactl")
        .arg("get-default-sink")
        .output()
        .map_err(|e| format!("pactl 실행 실패: {e}"))?;
    if !output.status.success() {
        let err = String::from_utf8_lossy(&output.stderr).trim().to_string();
        return Err(format!("기본 출력 장치 조회 실패: {err}"));
    }
    let sink = String::from_utf8_lossy(&output.stdout).trim().to_string();
    if sink.is_empty() {
        return Err("기본 출력 장치를 찾을 수 없습니다".into());
    }
    let monitor = format!("{sink}.monitor");

    let running = Arc::new(AtomicBool::new(true));
    let flag = running.clone();
    let (ready_tx, ready_rx) = mpsc::sync_channel::<Result<(), String>>(1);

    let monitor_for_thread = monitor.clone();
    let thread = std::thread::spawn(move || {
        run_loop(&monitor_for_thread, tx, flag, ready_tx);
    });

    match ready_rx.recv() {
        Ok(Ok(())) => {
            println!("[capture] {monitor}");
            Ok(Capture { running, thread: Some(thread) })
        }
        Ok(Err(e)) => {
            let _ = thread.join();
            Err(e)
        }
        Err(_) => {
            let _ = thread.join();
            Err("PulseAudio 캡처 시작 실패".into())
        }
    }
}

fn run_loop(
    monitor: &str,
    tx: AudioTx,
    running: Arc<AtomicBool>,
    ready_tx: mpsc::SyncSender<Result<(), String>>,
) {
    let Some(mut mainloop) = Mainloop::new() else {
        let _ = ready_tx.send(Err("PulseAudio 메인루프 생성 실패".into()));
        return;
    };
    let Some(mut context) = Context::new(&mainloop, "HearOneDevice") else {
        let _ = ready_tx.send(Err("PulseAudio 컨텍스트 생성 실패".into()));
        return;
    };
    if let Err(e) = context.connect(None, ContextFlagSet::NOFLAGS, None) {
        let _ = ready_tx.send(Err(e.to_string().unwrap_or_else(|| "PulseAudio 연결 실패".into())));
        return;
    }

    loop {
        match mainloop.iterate(true) {
            IterateResult::Success(_) => {}
            IterateResult::Quit(_) | IterateResult::Err(_) => {
                let _ = ready_tx.send(Err("PulseAudio 연결 실패".into()));
                return;
            }
        }
        match context.get_state() {
            ContextState::Ready => break,
            ContextState::Failed | ContextState::Terminated => {
                let _ = ready_tx.send(Err("PulseAudio 컨텍스트 연결 실패".into()));
                return;
            }
            _ => {}
        }
    }

    let spec = Spec {
        format: Format::FLOAT32NE,
        channels: CHANNELS as u8,
        rate: SAMPLE_RATE,
    };
    let buf_attr = BufferAttr {
        maxlength: u32::MAX,
        fragsize: CHUNK_BYTES as u32,
        ..Default::default()
    };
    let Some(stream) = Stream::new(&mut context, "capture", &spec, None) else {
        context.disconnect();
        let _ = ready_tx.send(Err("PulseAudio 스트림 생성 실패".into()));
        return;
    };
    let stream = Rc::new(RefCell::new(stream));

    if let Err(e) = stream.borrow_mut().connect_record(
        Some(monitor),
        Some(&buf_attr),
        StreamFlagSet::ADJUST_LATENCY,
    ) {
        context.disconnect();
        let _ = ready_tx.send(Err(e.to_string().unwrap_or_else(|| "PulseAudio 녹음 연결 실패".into())));
        return;
    }

    loop {
        match mainloop.iterate(true) {
            IterateResult::Success(_) => {}
            IterateResult::Quit(_) | IterateResult::Err(_) => {
                let _ = stream.borrow_mut().disconnect();
                context.disconnect();
                let _ = ready_tx.send(Err("PulseAudio 스트림 연결 실패".into()));
                return;
            }
        }
        match stream.borrow().get_state() {
            StreamState::Ready => break,
            StreamState::Failed | StreamState::Terminated => {
                let _ = stream.borrow_mut().disconnect();
                context.disconnect();
                let _ = ready_tx.send(Err("PulseAudio 스트림 준비 실패".into()));
                return;
            }
            _ => {}
        }
    }

    let stream_cb = Rc::clone(&stream);
    let mut pending = Vec::<u8>::with_capacity(CHUNK_BYTES * 2);
    stream.borrow_mut().set_read_callback(Some(Box::new(move |_| {
        let mut s = stream_cb.borrow_mut();
        loop {
            match s.peek() {
                Ok(PeekResult::Data(bytes)) => {
                    pending.extend_from_slice(bytes);
                    let _ = s.discard();
                }
                Ok(PeekResult::Hole(_)) => {
                    let _ = s.discard();
                }
                Ok(PeekResult::Empty) | Err(_) => break,
            }
        }
        let mut offset = 0;
        while pending.len() - offset >= CHUNK_BYTES {
            let samples = pending[offset..offset + CHUNK_BYTES]
                .chunks_exact(4)
                .map(|b| f32::from_ne_bytes([b[0], b[1], b[2], b[3]]))
                .collect();
            let _ = tx.send(Arc::new(AudioChunk {
                sample_rate: SAMPLE_RATE,
                channels: CHANNELS,
                samples,
            }));
            offset += CHUNK_BYTES;
        }
        if offset > 0 {
            pending.drain(..offset);
        }
    })));

    let _ = ready_tx.send(Ok(()));

    while running.load(Ordering::Relaxed) {
        if mainloop.prepare(Some(POLL_TIMEOUT)).is_err() {
            break;
        }
        if mainloop.poll().is_err() {
            break;
        }
        if !running.load(Ordering::Relaxed) {
            break;
        }
        if mainloop.dispatch().is_err() {
            break;
        }
        if matches!(
            stream.borrow().get_state(),
            StreamState::Failed | StreamState::Terminated
        ) || matches!(
            context.get_state(),
            ContextState::Failed | ContextState::Terminated
        ) {
            break;
        }
    }

    stream.borrow_mut().set_read_callback(None);
    let _ = stream.borrow_mut().disconnect();
    context.disconnect();
}
