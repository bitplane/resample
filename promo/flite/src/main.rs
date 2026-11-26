//! Speaks words with Flite's kal16 voice into WAV files, for the promo soundtrack.
//! Usage: promo-flite OUT_DIR NAME=TEXT[@STRETCH[@F0SHIFT]] ...
use std::path::Path;

fn main() {
    let mut args = std::env::args().skip(1);
    let out = args.next().expect("usage: promo-flite OUT_DIR NAME=TEXT[@STRETCH[@F0]] ...");
    std::fs::create_dir_all(&out).unwrap();
    for spec in args {
        let (name, rest) = spec.split_once('=').expect("NAME=TEXT");
        let mut parts = rest.split('@');
        let text = parts.next().unwrap();
        let stretch: f32 = parts.next().map_or(1.0, |s| s.parse().unwrap());
        let f0: f32 = parts.next().map_or(0.0, |s| s.parse().unwrap());
        let mut engine = flite_rs::Engine::new();
        assert!(engine.select_voice("kal16"));
        engine.set_duration_stretch(stretch);
        engine.set_f0_shift(f0);
        let audio = engine.synthesize(text);
        let spec = hound::WavSpec { channels: 1, sample_rate: audio.sample_rate, bits_per_sample: 16, sample_format: hound::SampleFormat::Int };
        let mut w = hound::WavWriter::create(Path::new(&out).join(format!("{name}.wav")), spec).unwrap();
        for s in &audio.samples { w.write_sample(*s).unwrap(); }
        w.finalize().unwrap();
        println!("{name}: {:.2} s", audio.samples.len() as f32 / audio.sample_rate as f32);
    }
}
