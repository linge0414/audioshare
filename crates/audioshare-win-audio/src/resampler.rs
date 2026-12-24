/// Lightweight real-time linear resampler + channel normalizer (any channel count -> stereo f32).
pub struct LinearStereoResampler {
    src_rate: u32,
    dst_rate: u32,
    src_channels: usize,
    step: f64,
    phase: f64,
    prev_l: f32,
    prev_r: f32,
    has_prev: bool,
}

impl LinearStereoResampler {
    pub fn new(src_rate: u32, dst_rate: u32, src_channels: u16) -> Self {
        let src_rate = src_rate.max(1);
        let dst_rate = dst_rate.max(1);
        Self {
            src_rate,
            dst_rate,
            src_channels: usize::from(src_channels.max(1)),
            step: src_rate as f64 / dst_rate as f64,
            phase: 0.0,
            prev_l: 0.0,
            prev_r: 0.0,
            has_prev: false,
        }
    }

    pub fn push_interleaved_f32<F>(&mut self, input: &[f32], mut emit: F)
    where
        F: FnMut(f32, f32),
    {
        let ch = self.src_channels;
        let frame_count = input.len() / ch;
        if frame_count == 0 {
            return;
        }

        // Fast path: already matching sample rate.
        if self.src_rate == self.dst_rate {
            for f in 0..frame_count {
                let (l, r) = extract_stereo(&input[f * ch..(f + 1) * ch]);
                emit(l, r);
            }
            return;
        }

        for f in 0..frame_count {
            let (curr_l, curr_r) = extract_stereo(&input[f * ch..(f + 1) * ch]);
            if !self.has_prev {
                self.prev_l = curr_l;
                self.prev_r = curr_r;
                self.has_prev = true;
                continue;
            }

            while self.phase < 1.0 {
                let t = self.phase as f32;
                let out_l = self.prev_l + (curr_l - self.prev_l) * t;
                let out_r = self.prev_r + (curr_r - self.prev_r) * t;
                emit(out_l, out_r);
                self.phase += self.step;
            }

            self.phase -= 1.0;
            self.prev_l = curr_l;
            self.prev_r = curr_r;
        }
    }
}

#[inline]
fn extract_stereo(frame: &[f32]) -> (f32, f32) {
    match frame.len() {
        0 => (0.0, 0.0),
        1 => (frame[0], frame[0]),
        _ => (frame[0], frame[1]),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn passthrough_when_rates_match() {
        let mut r = LinearStereoResampler::new(48_000, 48_000, 2);
        let input = [0.25f32, -0.25, 0.5, -0.5];
        let mut out = Vec::new();
        r.push_interleaved_f32(&input, |l, rd| out.push((l, rd)));
        assert_eq!(out, vec![(0.25, -0.25), (0.5, -0.5)]);
    }

    #[test]
    fn upsamples_44100_to_48000_close_to_expected_count() {
        let mut r = LinearStereoResampler::new(44_100, 48_000, 1);
        let input = vec![0.5f32; 4410]; // 100ms mono
        let mut out = Vec::new();
        r.push_interleaved_f32(&input, |l, rd| out.push((l, rd)));
        // 100ms at 48kHz = ~4800 frames (minus initial 1-sample priming)
        assert!((out.len() as isize - 4800).abs() <= 4);
        assert!((out[100].0 - 0.5).abs() < 1e-5);
        assert!((out[100].1 - 0.5).abs() < 1e-5);
    }
}
