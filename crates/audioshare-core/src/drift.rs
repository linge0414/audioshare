/// Stereo playout servo. Steady correction is limited to 800 ppm. A sustained
/// backlog can temporarily drain at up to 0.6% without skipping a whole frame.
pub struct DriftCompensator {
    smoothed_error: f64,
    current_ratio: f64,
    phase: f64,
    prev_l: f32,
    prev_r: f32,
    has_prev: bool,
}

impl Default for DriftCompensator {
    fn default() -> Self {
        Self::new()
    }
}

impl DriftCompensator {
    pub fn new() -> Self {
        Self {
            smoothed_error: 0.0,
            current_ratio: 1.0,
            phase: 0.0,
            prev_l: 0.0,
            prev_r: 0.0,
            has_prev: false,
        }
    }

    pub fn update_occupancy(&mut self, buffered_frames: usize, target_frames: usize) {
        self.update_timed(buffered_frames, target_frames, 20);
    }

    pub fn update_timed(&mut self, buffered: usize, target: usize, frame_ms: u16) {
        let dt = f64::from(frame_ms);
        let err = (buffered as f64 - target as f64) * dt;
        // Use elapsed audio time, so 5/10/20 ms presets have the same response.
        self.smoothed_error += (err - self.smoothed_error) * dt / (800.0 + dt);
        let delta = self.smoothed_error;
        let fine = (delta.signum() * (delta.abs() - dt * 0.4).max(0.0) * 12.0).clamp(-800.0, 800.0);
        let catch_up = ((delta - 60.0) * 40.0).clamp(0.0, 5200.0);
        let desired = 1.0 + (fine + catch_up) / 1_000_000.0;
        let limit = dt * 0.000002;
        self.current_ratio += (desired - self.current_ratio).clamp(-limit, limit);
        // Stop speeding up immediately if the queue is now running low.
        if buffered <= target {
            self.current_ratio = self.current_ratio.min(1.0);
        }
    }

    /// Returns current drift adjustment in parts-per-million (0 when idle).
    pub fn drift_ppm(&self) -> i32 {
        ((self.current_ratio - 1.0) * 1_000_000.0).round() as i32
    }

    /// Processes interleaved stereo `f32` frame into `out_f32` (interleaved stereo).
    pub fn process_stereo_f32(&mut self, input: &[f32], out: &mut Vec<f32>) {
        out.clear();
        if (self.current_ratio - 1.0).abs() < 1e-9 {
            out.extend_from_slice(input);
            if input.len() >= 2 {
                self.prev_l = input[input.len() - 2];
                self.prev_r = input[input.len() - 1];
                self.has_prev = true;
                self.phase = 0.0;
            }
            return;
        }

        let frames = input.len() / 2;
        out.reserve(input.len() + 8);
        for f in 0..frames {
            let curr_l = input[f * 2];
            let curr_r = input[f * 2 + 1];
            if !self.has_prev {
                self.prev_l = curr_l;
                self.prev_r = curr_r;
                self.has_prev = true;
                out.push(curr_l);
                out.push(curr_r);
                continue;
            }

            while self.phase < 1.0 {
                let t = self.phase as f32;
                out.push(self.prev_l + (curr_l - self.prev_l) * t);
                out.push(self.prev_r + (curr_r - self.prev_r) * t);
                self.phase += self.current_ratio;
            }
            self.phase -= 1.0;
            self.prev_l = curr_l;
            self.prev_r = curr_r;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn drift_compensator_stays_transparent_when_centered() {
        let mut dc = DriftCompensator::new();
        dc.update_occupancy(2, 2);
        assert_eq!(dc.drift_ppm(), 0);
        let input = vec![0.1f32, -0.1, 0.2, -0.2];
        let mut out = Vec::new();
        dc.process_stereo_f32(&input, &mut out);
        assert_eq!(out, input);
    }

    #[test]
    fn drift_compensator_adjusts_sample_count_under_sustained_error() {
        let mut dc = DriftCompensator::new();
        for _ in 0..200 {
            dc.update_occupancy(5, 2);
        }
        assert!((400..=800).contains(&dc.drift_ppm()));
        let input = vec![0.25f32; 960 * 2 * 5]; // 5 frames = 4800 stereo frames
        let mut out = Vec::new();
        dc.process_stereo_f32(&input, &mut out);
        let out_frames = out.len() / 2;
        assert!(out_frames < 4800 && out_frames >= 4790);
    }

    #[test]
    fn sustained_backlog_is_bounded_and_a_dip_cancels_catchup() {
        let mut dc = DriftCompensator::new();
        for _ in 0..400 {
            dc.update_timed(64, 8, 20);
        }
        assert_eq!(dc.drift_ppm(), 6000);
        dc.update_timed(2, 8, 20);
        assert!(dc.drift_ppm() <= 0);
        for _ in 0..400 {
            dc.update_timed(1, 8, 20);
        }
        assert_eq!(dc.drift_ppm(), -800);
    }
}
