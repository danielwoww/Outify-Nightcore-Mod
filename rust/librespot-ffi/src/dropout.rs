use std::time::Duration;

pub const EXTENDED: Duration = Duration::from_secs(30);

/// The outage timer never restarts when packets arrive. A stalled decoder gets
/// only a short allowance for scheduling jitter before reconnect takes over.
pub fn can_continue(extended: bool, elapsed: Duration, idle: Duration, validated: bool) -> bool {
    // Android can report the old validated network for a few hundred milliseconds
    // after the socket closes. Never wait out the buffer budget on a working network.
    if validated && elapsed >= Duration::from_secs(1) {
        return false;
    }
    let limit = if extended { EXTENDED } else { Duration::from_secs(5) };
    elapsed < limit && idle < Duration::from_millis(1500)
}

/// Only carry live local output through a validated network recovery. Never
/// keep a stalled decoder, or turn a settings restart into a playback transfer.
pub fn retain_decoder(online: bool, active: bool, can_play: bool, idle: Duration) -> bool {
    online && active && can_play && idle < Duration::from_millis(1500)
}

/// Rebuild a received Connect queue without asking Spotify to transfer a
/// session that has already gone away. The currently playing URI wins over
/// stale queue data, including after a skip.
pub fn resume_tracks(current: &str, queue: &[String]) -> Vec<String> {
    let mut tracks = vec![current.to_owned()];
    if let Some(index) = queue.iter().position(|uri| uri == current) {
        tracks.extend(queue[index + 1..].iter().filter(|uri| {
            uri.starts_with("spotify:track:") || uri.starts_with("spotify:episode:")
        }).cloned());
    }
    tracks
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_live_local_decoder_survives_revalidation() {
        assert!(retain_decoder(true, true, true, Duration::from_millis(40)));
        assert!(!retain_decoder(false, true, true, Duration::ZERO));
        assert!(!retain_decoder(true, false, true, Duration::ZERO));
        assert!(!retain_decoder(true, true, false, Duration::ZERO));
        assert!(!retain_decoder(true, true, true, Duration::from_secs(2)));
    }

    #[test]
    fn inherited_queue_resumes_at_current_track_without_a_server_transfer() {
        let queue = ["spotify:track:a", "spotify:track:b", "spotify:delimiter", "spotify:track:c"].map(String::from);
        assert_eq!(resume_tracks("spotify:track:b", &queue), ["spotify:track:b", "spotify:track:c"]);
        assert_eq!(resume_tracks("spotify:track:d", &queue), ["spotify:track:d"]);
        assert_eq!(resume_tracks("spotify:track:d", &[]), ["spotify:track:d"]);
    }

    #[test]
    fn reconnect_when_android_revalidates_instead_of_waiting_thirty_seconds() {
        for ms in [2867, 3515, 5572] {
            let elapsed = Duration::from_millis(ms);
            assert!(can_continue(true, elapsed, Duration::ZERO, false));
            assert!(!can_continue(true, elapsed, Duration::ZERO, true));
        }
    }

    #[test]
    fn socket_loss_can_precede_android_network_loss() {
        assert!(can_continue(true, Duration::from_millis(200), Duration::ZERO, true));
        assert!(!can_continue(true, Duration::from_secs(1), Duration::ZERO, true));
    }

    #[test]
    fn bounded_even_with_a_full_cache() {
        assert!(can_continue(false, Duration::from_secs(4), Duration::ZERO, false));
        assert!(!can_continue(false, Duration::from_secs(5), Duration::ZERO, false));
        assert!(can_continue(true, Duration::from_secs(29), Duration::ZERO, false));
        assert!(!can_continue(true, EXTENDED, Duration::ZERO, false));
    }

    #[test]
    fn no_packets_means_early_reconnect_in_either_mode() {
        for extended in [true, false] {
            assert!(can_continue(extended, Duration::from_secs(2), Duration::from_millis(1499), false));
            assert!(!can_continue(extended, Duration::from_secs(2), Duration::from_millis(1500), false));
        }
    }
}
