use std::sync::Mutex;
use std::time::{Duration, Instant};

/// Only a single receiver can steer a shared Opus encoder. Use existing
/// heartbeat counters so older phones and relays need no protocol changes.
#[derive(Default)]
pub struct NetworkRate(Mutex<History>);

#[derive(Default)]
struct History {
    previous: Option<(Instant, u32)>,
    weak: u8,
    clean: u8,
    level: u8,
}

impl NetworkRate {
    pub fn report(&self, lost: u32, jitter_ms: u16, frame_ms: u16) {
        if let Ok(mut state) = self.0.lock() {
            state.record(Instant::now(), lost, jitter_ms, frame_ms);
        }
    }

    pub fn reset(&self) {
        if let Ok(mut state) = self.0.lock() {
            *state = History::default();
        }
    }

    pub fn limit(&self, requested: u16, listeners: usize) -> u16 {
        let Ok(mut state) = self.0.try_lock() else {
            return requested;
        };
        if listeners != 1
            || state
                .previous
                .is_some_and(|(at, _)| at.elapsed() > Duration::from_secs(12))
        {
            *state = History::default();
        }
        state.limit(requested)
    }
}

impl History {
    fn record(&mut self, now: Instant, lost: u32, jitter_ms: u16, frame_ms: u16) {
        let Some((at, old)) = self.previous else {
            self.previous = Some((now, lost));
            return;
        };
        let elapsed = now.duration_since(at).as_millis();
        if lost < old || elapsed > 12_000 {
            *self = Self {
                previous: Some((now, lost)),
                ..Self::default()
            };
            return;
        }
        if elapsed < 1500 {
            return;
        }
        self.previous = Some((now, lost));
        // Fraction of wall time concealed, not a packet loss estimate during DTX.
        let gap_ms = u128::from(lost - old) * u128::from(frame_ms);
        if gap_ms * 100 >= elapsed * 3 || jitter_ms >= 60 {
            self.clean = 0;
            self.weak += 1;
            if self.weak >= 2 {
                self.level = (self.level + 1).min(2);
                self.weak = 0;
            }
        } else {
            self.weak = 0;
            if gap_ms * 100 < elapsed && jitter_ms < 20 {
                self.clean += 1;
                if self.clean >= 5 {
                    self.level = self.level.saturating_sub(1);
                    self.clean = 0;
                }
            } else {
                self.clean = 0;
            }
        }
    }

    fn limit(&self, requested: u16) -> u16 {
        let percent = [100, 75, 50][self.level as usize];
        (requested * percent / 100).max(48).min(requested)
    }
}

#[test]
fn sustained_weak_link_backs_off_and_recovers_gradually() {
    let mut h = History::default();
    let t = Instant::now();
    for i in 0..=4 {
        h.record(t + Duration::from_secs(4 * i), 10 * i as u32, 2, 20);
        assert_eq!(h.limit(128), [128, 128, 96, 96, 64][i as usize]);
    }
    assert_eq!(h.limit(64), 48);
    assert_eq!(h.limit(32), 32);
    for i in 5..=9 {
        h.record(t + Duration::from_secs(4 * i), 40, 3, 20);
    }
    assert_eq!(h.limit(128), 96);
    h.record(t + Duration::from_secs(40), 0, 1, 20);
    assert_eq!(h.limit(128), 128);
}
