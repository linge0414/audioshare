use std::collections::BTreeMap;
use std::time::Instant;

#[derive(Debug, Clone, Copy, Default)]
pub struct JitterMetrics {
    pub buffered_frames: usize,
    pub target_frames: usize,
    pub frame_duration_ms: u16,
    pub jitter_ms: f32,
    pub packets_received: u64,
    pub packets_lost: u64,
    pub plc_frames: u64,
    pub late_dropped: u64,
    pub overflow_dropped: u64,
}

#[derive(Debug, PartialEq, Eq)]
pub enum PopOutcome {
    /// Still priming initial jitter buffer; caller should wait or output silence.
    Wait,
    /// Ordered audio payload ready for decoding.
    Packet(Vec<u8>),
    /// Expected sequence was lost, but `seq + 1` is available for Opus in-band FEC.
    MissingWithNext(Vec<u8>),
    /// Expected sequence was lost and no FEC packet is available; run Opus PLC.
    Lost,
}

/// Sequence-ordered adaptive jitter buffer with RFC 3550 inter-arrival jitter estimation.
/// Supports two transport modes:
/// - `ordered_stream = false` (LAN UDP): skips missing gaps when newer packets are waiting (PLC/FEC).
/// - `ordered_stream = true` (USB TCP / Relay WSS): never skips un-received packets or drops
///   delayed bursts as late, since TCP guarantees ordered lossless delivery.
pub struct AdaptiveJitterBuffer {
    frame_duration_ms: u16,
    min_frames: usize,
    max_frames: usize,
    base_target_frames: usize,
    target_frames: usize,
    stable_ms: u32,
    ordered_stream: bool,

    primed: bool,
    next_seq: Option<u32>,
    consecutive_losses: usize,
    queue: BTreeMap<i64, Vec<u8>>,
    seq_epoch: i64,
    last_raw_seq: Option<u32>,

    last_arrival: Option<Instant>,
    last_ts_ms: Option<f64>,
    jitter_ms: f64,

    packets_received: u64,
    packets_lost: u64,
    plc_frames: u64,
    late_dropped: u64,
    overflow_dropped: u64,
}

impl AdaptiveJitterBuffer {
    pub fn new(frame_duration_ms: u16, target_jitter_ms: u16) -> Self {
        Self::new_with_mode(frame_duration_ms, target_jitter_ms, false)
    }

    pub fn new_with_mode(
        frame_duration_ms: u16,
        target_jitter_ms: u16,
        ordered_stream: bool,
    ) -> Self {
        let frame_ms = frame_duration_ms.max(1);
        let base_target = target_jitter_ms.div_ceil(frame_ms).max(1) as usize;
        // Support custom buffers up to 3000ms (e.g. 600 frames at 5ms, 150 frames at 20ms).
        let hard_max_frames = (3000usize / usize::from(frame_ms)).max(base_target + 20);
        let min_frames = if ordered_stream {
            base_target
        } else {
            base_target.clamp(1, 2)
        };
        let max_frames = if ordered_stream {
            base_target + 20
        } else {
            (base_target * 2).max(base_target + 6).min(hard_max_frames)
        };
        Self {
            frame_duration_ms: frame_ms,
            min_frames,
            max_frames,
            base_target_frames: base_target,
            target_frames: base_target,
            stable_ms: 0,
            ordered_stream,
            primed: false,
            next_seq: None,
            consecutive_losses: 0,
            queue: BTreeMap::new(),
            seq_epoch: 0,
            last_raw_seq: None,
            last_arrival: None,
            last_ts_ms: None,
            jitter_ms: 0.0,
            packets_received: 0,
            packets_lost: 0,
            plc_frames: 0,
            late_dropped: 0,
            overflow_dropped: 0,
        }
    }

    // Keep the sequence cursor, queued audio and counters across WSS/UDP handoffs.
    pub fn change_route(&mut self, target_ms: u16, ordered: bool) {
        let limits = Self::new_with_mode(self.frame_duration_ms, target_ms, ordered);
        self.ordered_stream = ordered;
        self.base_target_frames = limits.base_target_frames;
        // A live switch must not discard already queued frames on the next push.
        self.target_frames = limits.target_frames.max(self.queue.len());
        self.stable_ms = 0;
        self.min_frames = limits.min_frames;
        self.max_frames = limits.max_frames;
        self.last_arrival = None;
        self.last_ts_ms = None;
        self.jitter_ms = 0.0;
        self.consecutive_losses = 0;
    }

    pub fn push(&mut self, seq: u32, payload: Vec<u8>) {
        self.push_at(seq, payload, Instant::now());
    }

    pub fn push_at(&mut self, seq: u32, payload: Vec<u8>, now: Instant) {
        self.packets_received += 1;

        if self
            .next_seq
            .is_some_and(|expected| seq_diff(seq, expected) < 0)
        {
            self.late_dropped += 1;
            return;
        }

        // Unwrap 32-bit sequence into monotonic 64-bit key.
        let ext_seq = self.unwrap_seq(seq);

        // Update RFC 3550 inter-arrival jitter estimator.
        let pkt_ts_ms = ext_seq as f64 * f64::from(self.frame_duration_ms);
        if let (Some(prev_arr), Some(prev_ts)) = (self.last_arrival, self.last_ts_ms) {
            let arrival_diff_ms = now.saturating_duration_since(prev_arr).as_secs_f64() * 1000.0;
            let ts_diff_ms = pkt_ts_ms - prev_ts;
            let d = (arrival_diff_ms - ts_diff_ms).abs();
            // Silence suppression pauses audio sequence numbers. Exclude idle time.
            if !self.primed && self.queue.is_empty() && arrival_diff_ms > 500.0 {
                self.jitter_ms = 0.0;
                self.target_frames = self.base_target_frames;
                self.stable_ms = 0;
            } else {
                self.jitter_ms += (d - self.jitter_ms) / 16.0;
            }
            self.recompute_target();
        }
        self.last_arrival = Some(now);
        self.last_ts_ms = Some(pkt_ts_ms);

        match self.next_seq {
            None => {
                self.next_seq = Some(seq);
                self.queue.insert(ext_seq, payload);
            }
            Some(expected) => {
                let diff = seq_diff(seq, expected);
                if diff > 1200 {
                    // Large discontinuity (e.g. sender restarted or long silence); resync cleanly.
                    self.queue.clear();
                    self.primed = false;
                    self.consecutive_losses = 0;
                    self.next_seq = Some(seq);
                }
                self.queue.insert(ext_seq, payload);
            }
        }

        // Prevent unbounded latency growth during network bursts while preserving large user buffers.
        let headroom = if self.ordered_stream {
            (self.target_frames / 4).max(20)
        } else {
            (self.target_frames / 3).max(4)
        };
        let hard_cap = self.target_frames + headroom;
        while self.queue.len() > hard_cap {
            if let Some((&oldest_key, _)) = self.queue.iter().next() {
                self.queue.remove(&oldest_key);
                self.overflow_dropped += 1;
                if let Some((&new_head, _)) = self.queue.iter().next() {
                    self.next_seq = Some(new_head as u32);
                }
            } else {
                break;
            }
        }
    }

    pub fn pop(&mut self) -> PopOutcome {
        let Some(expected) = self.next_seq else {
            return PopOutcome::Wait;
        };

        if !self.primed {
            if self.queue.len() < self.target_frames {
                return PopOutcome::Wait;
            }
            self.primed = true;
        }

        let expected_key = self.seq_to_ext(expected);
        if let Some(payload) = self.queue.remove(&expected_key) {
            self.next_seq = Some(expected.wrapping_add(1));
            self.consecutive_losses = 0;
            return PopOutcome::Packet(payload);
        }

        // Queue is completely empty (network burst stall / TCP delay / sender silence).
        // Do NOT advance `next_seq` while empty — otherwise arriving packets get falsely
        // dropped as `late_dropped`! Wait and re-prime cleanly on TCP, or wait briefly on UDP.
        if self.queue.is_empty() {
            self.stable_ms = 0;
            self.consecutive_losses += 1;
            if self.ordered_stream {
                // Re-prime immediately so next TCP burst refills the cushion before resuming.
                self.primed = false;
                // Automatically expand target slightly on repeated relay stalls (capped by max_frames).
                if self.target_frames < self.max_frames {
                    self.target_frames = (self.target_frames + 2).min(self.max_frames);
                }
                return PopOutcome::Wait;
            }
            if self.consecutive_losses > 3 {
                self.target_frames = (self.target_frames + 1).min(self.max_frames);
                self.primed = false;
                self.consecutive_losses = 0;
                return PopOutcome::Wait;
            }
            // Hold playout head on UDP while waiting for delayed packet.
            return PopOutcome::Wait;
        }

        // For reliable ordered streams (TCP/WSS), if a gap appears because the sender dropped
        // a frame before sending, jump straight to the earliest available key rather than stalling.
        if self.ordered_stream {
            if let Some((&head_key, _)) = self.queue.iter().next() {
                if let Some(payload) = self.queue.remove(&head_key) {
                    let skipped = (head_key - expected_key).max(0) as u64;
                    self.packets_lost += skipped;
                    self.next_seq = Some((head_key as u32).wrapping_add(1));
                    self.consecutive_losses = 0;
                    return PopOutcome::Packet(payload);
                }
            }
            return PopOutcome::Wait;
        }

        // Unreliable UDP: newer packets are waiting behind the missing sequence -> conceal loss.
        self.consecutive_losses += 1;
        self.packets_lost += 1;
        self.plc_frames += 1;
        let next_key = expected_key + 1;
        self.next_seq = Some(expected.wrapping_add(1));

        if let Some(next_pkt) = self.queue.get(&next_key) {
            PopOutcome::MissingWithNext(next_pkt.clone())
        } else {
            PopOutcome::Lost
        }
    }

    pub fn buffered_frames(&self) -> usize {
        self.queue.len()
    }

    pub fn target_frames(&self) -> usize {
        self.target_frames
    }

    pub fn metrics(&self) -> JitterMetrics {
        JitterMetrics {
            buffered_frames: self.queue.len(),
            target_frames: self.target_frames,
            frame_duration_ms: self.frame_duration_ms,
            jitter_ms: self.jitter_ms as f32,
            packets_received: self.packets_received,
            packets_lost: self.packets_lost,
            plc_frames: self.plc_frames,
            late_dropped: self.late_dropped,
            overflow_dropped: self.overflow_dropped,
        }
    }

    fn recompute_target(&mut self) {
        let desired_ms = (self.base_target_frames as f64 * f64::from(self.frame_duration_ms))
            .max(self.jitter_ms * 2.5 + f64::from(self.frame_duration_ms));
        let desired_frames = (desired_ms / f64::from(self.frame_duration_ms)).ceil() as usize;
        let target = desired_frames.clamp(self.min_frames, self.max_frames);
        // Respond quickly to bursts, then release one frame at a time. Require
        // both stable arrivals and enough headroom to avoid a drop on shrink.
        if target >= self.target_frames {
            self.target_frames = target;
            self.stable_ms = 0;
        } else if self.primed {
            self.stable_ms = self.stable_ms.saturating_add(u32::from(self.frame_duration_ms));
            if self.stable_ms >= 1500 && self.queue.len() <= self.target_frames {
                self.target_frames -= 1;
                self.stable_ms = 0;
            }
        }
    }

    fn unwrap_seq(&mut self, seq: u32) -> i64 {
        if let Some(prev) = self.last_raw_seq {
            let delta = seq_diff(seq, prev);
            if delta > 0 && seq < prev {
                self.seq_epoch += 1i64 << 32;
            } else if delta < 0 && seq > prev {
                self.seq_epoch -= 1i64 << 32;
            }
        }
        self.last_raw_seq = Some(seq);
        self.seq_epoch + i64::from(seq)
    }

    fn seq_to_ext(&self, seq: u32) -> i64 {
        let mut ext = self.seq_epoch + i64::from(seq);
        if let Some(last) = self.last_raw_seq {
            let delta = seq_diff(seq, last);
            if delta < 0 && seq > last {
                ext -= 1i64 << 32;
            } else if delta > 0 && seq < last {
                ext += 1i64 << 32;
            }
        }
        ext
    }
}

#[inline]
fn seq_diff(a: u32, b: u32) -> i32 {
    a.wrapping_sub(b) as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reorders_out_of_order_packets_and_recovers_missing_with_fec() {
        let mut jb = AdaptiveJitterBuffer::new(20, 40); // base target = 2 frames
        jb.push(0, vec![0]);
        assert_eq!(jb.pop(), PopOutcome::Wait); // waiting for 2 frames

        jb.push(2, vec![2]); // seq 1 missing, seq 2 arrived
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![0]));
        assert_eq!(jb.pop(), PopOutcome::MissingWithNext(vec![2]));
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![2]));
        assert_eq!(jb.metrics().packets_lost, 1);
    }

    #[test]
    fn ordered_stream_waits_and_reprimes_without_dropping_delayed_packets() {
        let mut jb = AdaptiveJitterBuffer::new_with_mode(20, 80, true); // 4 frames
        jb.push(0, vec![0]);
        jb.push(1, vec![1]);
        jb.push(2, vec![2]);
        jb.push(3, vec![3]);
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![0]));
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![1]));
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![2]));
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![3]));
        // Queue empty due to TCP burst stall -> Wait without skipping seq 4!
        assert_eq!(jb.pop(), PopOutcome::Wait);
        assert_eq!(jb.metrics().packets_lost, 0);
        // Delayed seq 4 arrives later; must be accepted, NOT dropped as late!
        jb.push(4, vec![4]);
        assert_eq!(jb.target_frames(), 6);
        assert_eq!(jb.metrics().late_dropped, 0);
        for s in 5..12 {
            jb.push(s, vec![s as u8]);
        }
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![4]));
        assert_eq!(jb.metrics().packets_lost, 0);
        assert_eq!(jb.metrics().late_dropped, 0);
    }

    #[test]
    fn route_change_preserves_audio_and_switches_gap_policy() {
        let mut jb = AdaptiveJitterBuffer::new_with_mode(20, 240, true);
        jb.push(1, vec![1]);
        jb.push(3, vec![3]);
        jb.change_route(40, false);
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![1]));
        assert_eq!(jb.pop(), PopOutcome::MissingWithNext(vec![3]));
        jb.change_route(120, true);
        assert_eq!(jb.target_frames(), 6);
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![3]));
        assert_eq!(jb.metrics().packets_lost, 1);
    }

    #[test]
    fn silence_does_not_inflate_usb_latency() {
        let mut jb = AdaptiveJitterBuffer::new_with_mode(5, 10, true);
        let t = Instant::now();
        jb.push_at(0, vec![0], t);
        jb.push_at(1, vec![1], t + std::time::Duration::from_millis(5));
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![0]));
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![1]));
        assert_eq!(jb.pop(), PopOutcome::Wait);
        jb.push_at(2, vec![2], t + std::time::Duration::from_secs(60));
        assert_eq!(jb.target_frames(), 2);
        assert_eq!(jb.metrics().jitter_ms, 0.0);
    }

    #[test]
    fn empty_udp_waits_do_not_count_as_concealment() {
        let mut jb = AdaptiveJitterBuffer::new(10, 10);
        jb.push(1, vec![1]);
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![1]));
        for _ in 0..5 {
            assert_eq!(jb.pop(), PopOutcome::Wait);
        }
        assert_eq!(jb.metrics().plc_frames, 0);
        assert_eq!(jb.metrics().packets_lost, 0);
    }

    #[test]
    fn drops_late_packets_behind_playout_head() {
        let mut jb = AdaptiveJitterBuffer::new(20, 40);
        jb.push(10, vec![10]);
        jb.push(11, vec![11]);
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![10]));
        let before = jb.metrics().jitter_ms;
        jb.push(9, vec![9]); // late
        assert_eq!(jb.metrics().jitter_ms, before);
        assert_eq!(jb.metrics().late_dropped, 1);
    }

    #[test]
    fn burst_cushion_decays_only_after_stable_playout() {
        let mut jb = AdaptiveJitterBuffer::new(20, 60);
        jb.primed = true;
        jb.jitter_ms = 70.0;
        jb.recompute_target();
        assert_eq!(jb.target_frames(), 9);
        jb.jitter_ms = 1.0;
        for _ in 0..74 {
            jb.recompute_target();
        }
        assert_eq!(jb.target_frames(), 9);
        jb.recompute_target();
        assert_eq!(jb.target_frames(), 8);
        for _ in 0..500 {
            jb.recompute_target();
        }
        assert_eq!(jb.target_frames(), 3);
    }

    #[test]
    fn switching_to_direct_keeps_the_relay_backlog() {
        let mut jb = AdaptiveJitterBuffer::new_with_mode(20, 600, true);
        for i in 0..30 {
            jb.push(i, vec![i as u8]);
        }
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![0]));
        jb.change_route(160, false);
        jb.push(30, vec![30]);
        assert_eq!(jb.pop(), PopOutcome::Packet(vec![1]));
        assert_eq!(jb.metrics().overflow_dropped, 0);
    }
}
