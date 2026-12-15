// docs/FEATURES.md: 소리 캡처
use crate::audio::{AudioChunk, AudioTx};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::SampleFormat;
use std::sync::Arc;

pub struct Capture {
    _stream: cpal::Stream,
}

pub fn start(tx: AudioTx) -> Result<Capture, String> {
    let device = cpal::default_host()
        .default_output_device()
        .ok_or("출력 장치를 찾을 수 없습니다")?;
    let supported = device.default_output_config().map_err(|e| e.to_string())?;
    let sample_format = supported.sample_format();
    let config: cpal::StreamConfig = supported.into();
    let (sample_rate, channels) = (config.sample_rate, config.channels);

    let err_fn = |err| eprintln!("[capture] {err}");
    let stream = match sample_format {
        SampleFormat::F32 => device.build_input_stream(
            &config,
            move |data: &[f32], _: &cpal::InputCallbackInfo| {
                send_chunk(&tx, sample_rate, channels, data.to_vec());
            },
            err_fn,
            None,
        ),
        SampleFormat::I16 => device.build_input_stream(
            &config,
            move |data: &[i16], _: &cpal::InputCallbackInfo| {
                let samples = data.iter().map(|&s| f32::from(s) / 32768.0).collect();
                send_chunk(&tx, sample_rate, channels, samples);
            },
            err_fn,
            None,
        ),
        SampleFormat::U16 => device.build_input_stream(
            &config,
            move |data: &[u16], _: &cpal::InputCallbackInfo| {
                let samples = data.iter().map(|&s| (f32::from(s) - 32768.0) / 32768.0).collect();
                send_chunk(&tx, sample_rate, channels, samples);
            },
            err_fn,
            None,
        ),
        other => return Err(format!("지원하지 않는 오디오 샘플 형식: {other:?}")),
    }
    .map_err(|e| e.to_string())?;
    stream.play().map_err(|e| e.to_string())?;

    Ok(Capture { _stream: stream })
}

fn send_chunk(tx: &AudioTx, sample_rate: u32, channels: u16, samples: Vec<f32>) {
    let _ = tx.send(Arc::new(AudioChunk { sample_rate, channels, samples }));
}
