//! The whole driver against the in-memory DAC: open, pick a format, set the clock, stream, and check what arrived.

mod support;

use stash_usbaudio::clock::RateCheck;
use stash_usbaudio::error::{Error, TransportError};
use stash_usbaudio::fake::{Event, FakeDevice};
use stash_usbaudio::format::SourceFormat;
use stash_usbaudio::output::{MAX_PACKETS_QUEUED, OutputOptions, PcmSource, SpeedSource, UsbOutput};
use stash_usbaudio::transport::{Setup, Speed};
use stash_usbaudio::volume::{self, StartVolume};
use std::time::Duration;
use support::{MemorySource, song_bytes, uac1_dongle, uac2_dac};

const ALL_RATES: [u32; 8] = [44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000];
const OUT: u8 = 0x01;
const NO_WAIT: Duration = Duration::ZERO;

fn song(rate: u32, bits: u8, channels: u8) -> SourceFormat {
    SourceFormat { sample_rate: rate, bits, channels }
}

/// No fade-in, so the bytes on the wire can be compared with the song from its first sample.
fn no_ramp() -> OutputOptions {
    OutputOptions { ramp_ms: 0, ..OutputOptions::default() }
}

fn uac2(options: OutputOptions) -> UsbOutput<FakeDevice> {
    let raw = uac2_dac(true);
    let device = FakeDevice::new(&raw).with_clock(41, &ALL_RATES, 48000);
    UsbOutput::open(device, &raw, options).unwrap()
}

/// Pumps until the source has drained. Returns the number of pump calls.
fn play_out(output: &mut UsbOutput<FakeDevice>, source: &mut dyn PcmSource) -> usize {
    for calls in 1..100_000 {
        if output.pump(source, NO_WAIT).unwrap().drained {
            return calls;
        }
    }
    panic!("the output never drained");
}

/// The hardware start every test uses unless it is about the start itself: the DAC at -20 dB.
const QUIET: StartVolume = StartVolume::Hardware { level: -20 * volume::DB };

#[test]
fn every_byte_of_a_cd_song_arrives_unchanged_on_a_uac2_dac() {
    let mut output = uac2(no_ramp());
    let format = output.configure(song(44100, 16, 2)).unwrap().clone();
    assert_eq!((format.setting.interface, format.setting.alt_setting), (1, 1));
    assert_eq!(format.setting.padding_bits, 0);
    assert_eq!(format.rate_check, RateCheck::Confirmed);
    assert_eq!(output.transport().clock_rate(41), 44100);
    assert_eq!(output.speed(), (Speed::High, SpeedSource::Reported));

    // Three seconds of song, and a tail that does not fill a transfer.
    let data = song_bytes(44100 * 4 * 3 + 4 * 37);
    let mut source = MemorySource::new(data.clone());
    output.start(QUIET).unwrap();
    play_out(&mut output, &mut source);

    let received = output.transport().received(OUT);
    assert_eq!(&received[..data.len()], &data[..], "the song, byte for byte");
    assert!(received[data.len()..].iter().all(|b| *b == 0), "then silence to the end of the last transfer");
    assert!(received.len() - data.len() < 4 * 6 * 32, "and no more than one transfer of it");

    // 44.1 kHz in 125 µs packets: 5 or 6 frames each.
    let sizes = output.transport().packet_sizes(OUT);
    assert!(sizes.iter().all(|s| *s == 20 || *s == 24));
    assert_eq!(sizes.iter().sum::<usize>(), received.len());

    let stats = output.stats();
    assert_eq!(stats.frames_played, data.len() as u64 / 4);
    assert_eq!((stats.underruns, stats.lost_packets, stats.frames_in_flight), (0, 0, 0));
    assert!(output.transport().violations.is_empty(), "{:?}", output.transport().violations);
    assert!(output.is_bit_perfect());
}

#[test]
fn the_device_is_set_up_in_the_order_dacs_need() {
    let mut output = uac2(no_ramp());
    output.configure(song(96000, 24, 2)).unwrap();
    let events = &output.transport().events;
    let position = |wanted: &dyn Fn(&Event) -> bool| {
        events.iter().position(wanted).unwrap_or_else(|| panic!("missing event in {events:?}"))
    };
    let claim_control = position(&|e| *e == Event::Claim { interface: 0, detach: true });
    let claim_stream = position(&|e| *e == Event::Claim { interface: 1, detach: true });
    let idle = position(&|e| *e == Event::SetAlt { interface: 1, alt: 0 });
    // SET CUR of the sampling frequency (control selector 1) on clock source 41 of interface 0: 96000 Hz.
    let set_rate = position(&|e| {
        *e == Event::ControlOut(
            Setup { request_type: 0x21, request: 0x01, value: 0x0100, index: 41 << 8 },
            96000u32.to_le_bytes().to_vec(),
        )
    });
    let open = position(&|e| *e == Event::SetAlt { interface: 1, alt: 2 });
    assert!(claim_control < claim_stream && claim_stream < idle && idle < set_rate && set_rate < open, "{events:?}");
    // The clock was asked for its rates (RANGE) before anything was chosen, and read back after it was set.
    let range = position(&|e| matches!(e, Event::ControlIn(s) if s.request == 0x02 && s.index == 41 << 8));
    assert!(range < idle);
    let read_back = events[set_rate..open]
        .iter()
        .any(|e| matches!(e, Event::ControlIn(s) if s.request == 0x01 && s.value == 0x0100 && s.index == 41 << 8));
    assert!(read_back, "{events:?}");
    assert!(!events.iter().any(|e| matches!(e, Event::SubmitOut { .. })), "nothing is sent before the first pump");
}

#[test]
fn every_rate_and_width_plays_bit_exact_at_high_speed() {
    for rate in ALL_RATES {
        for bits in [16u8, 24, 32] {
            let mut output = uac2(no_ramp());
            let format = output.configure(song(rate, bits, 2)).unwrap().clone();
            assert_eq!(format.setting.wire.bit_resolution, bits, "{rate} Hz {bits}-bit");
            let frame = bits as usize / 8 * 2;
            let data = song_bytes(rate as usize / 10 * frame + frame * 3);
            let mut source = MemorySource::new(data.clone());
            output.start(QUIET).unwrap();
            play_out(&mut output, &mut source);
            let received = output.transport().received(OUT);
            assert_eq!(&received[..data.len()], &data[..], "{rate} Hz {bits}-bit");
            assert!(received[data.len()..].iter().all(|b| *b == 0));
            assert_eq!(output.transport().clock_rate(41), rate);
            assert_eq!(output.stats().frames_played, (data.len() / frame) as u64);
        }
    }
}

#[test]
fn a_16_bit_song_on_the_widest_setting_is_the_same_samples_over_zero_bytes() {
    let mut output = uac2(OutputOptions { widest: true, ..no_ramp() });
    let format = output.configure(song(48000, 16, 2)).unwrap().clone();
    assert_eq!((format.setting.alt_setting, format.setting.padding_bits), (3, 16));
    let data = song_bytes(48000 * 4 / 5);
    let mut source = MemorySource::new(data.clone());
    output.start(QUIET).unwrap();
    play_out(&mut output, &mut source);
    let received = output.transport().received(OUT);
    for (sample, slot) in data.chunks_exact(2).zip(received.chunks_exact(4)) {
        assert_eq!(slot, [0, 0, sample[0], sample[1]]);
    }
    assert!(output.is_bit_perfect());
}

#[test]
fn a_rate_the_dac_lacks_is_refused_and_the_dac_is_left_alone() {
    let raw = uac2_dac(true);
    let device = FakeDevice::new(&raw).with_clock(41, &[44100, 48000, 96000], 48000);
    let mut output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
    let error = output.configure(song(88200, 24, 2)).unwrap_err();
    let Error::NoFormat(no) = &error else { panic!("{error:?}") };
    assert_eq!(no.refused.len(), 3);
    assert!(error.to_string().contains("rate not offered (offers 44100/48000/96000 Hz)"), "{error}");
    // No stream was opened, and the clock is where it was.
    assert_eq!(output.transport().alt_setting(1), 0);
    assert_eq!(output.transport().clock_rate(41), 48000);
    assert!(!output.transport().events.iter().any(|e| matches!(e, Event::ControlOut(..))));
    assert!(output.format().is_none());
    // A rate it does have still works afterwards.
    assert!(output.configure(song(96000, 24, 2)).is_ok());
}

#[test]
fn a_clock_that_takes_a_rate_and_does_not_change_is_caught_by_the_read_back() {
    let raw = uac2_dac(true);
    let mut device = FakeDevice::new(&raw);
    // The clock lists nothing (RANGE stalls) and swallows any SET CUR.
    device.clock_mut(41).ranges.clear();
    device.clock_mut(41).ignores_unlisted = true;
    let mut output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
    let error = output.configure(song(44100, 16, 2)).unwrap_err();
    assert_eq!(error, Error::Clock("clock source 41 was set to 44100 Hz and reports 48000 Hz".into()));
    assert_eq!(output.transport().alt_setting(1), 0, "no stream at the wrong rate");
    // The rate it is at needs no trust: it reads back.
    assert_eq!(output.configure(song(48000, 16, 2)).unwrap().rate_check, RateCheck::Confirmed);
}

#[test]
fn songs_of_the_same_rate_follow_each_other_without_touching_the_device() {
    let mut output = uac2(no_ramp());
    // The host finishes one transfer per pump, so the endpoint's queue stays filled, as on a real bus.
    output.transport_mut().completions_per_reap = 1;
    output.configure(song(44100, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    // A length that ends in the middle of a transfer, and of a packet.
    let first = song_bytes(44100 * 4 + 4 * 3);
    let mut source = MemorySource::new(first.clone());
    source.ends = false;
    while source.remaining() > 0 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    // The first song's source is empty and has not ended: the output waits, it does not fill in silence.
    output.pump(&mut source, NO_WAIT).unwrap();
    assert_eq!(output.stats().underruns, 0);
    let events_before = output.transport().events.iter().filter(|e| !matches!(e, Event::SubmitOut { .. } | Event::SubmitIn { .. })).count();

    // The next song: same format. Nothing is sent to the device, and the stream goes on.
    output.configure(song(44100, 16, 2)).unwrap();
    let second: Vec<u8> = song_bytes(44100 * 4).into_iter().rev().collect();
    let mut source = MemorySource::new(second.clone());
    play_out(&mut output, &mut source);
    let events_after = output.transport().events.iter().filter(|e| !matches!(e, Event::SubmitOut { .. } | Event::SubmitIn { .. })).count();
    assert_eq!(events_before, events_after);

    let received = output.transport().received(OUT);
    let joined: Vec<u8> = first.iter().chain(&second).copied().collect();
    assert_eq!(&received[..joined.len()], &joined[..], "one song runs into the next with not a byte between");
    assert_eq!(output.stats().frames_played, 2 * 44100 + 3);
    assert_eq!(output.stats().underruns, 0);
}

#[test]
fn a_song_of_another_width_at_the_same_rate_keeps_the_stream_when_the_setting_holds_it() {
    let mut output = uac2(no_ramp());
    output.transport_mut().completions_per_reap = 1;
    // A 24-bit song first: the stream is on the 24-bit setting.
    output.configure(song(96000, 24, 2)).unwrap();
    output.start(QUIET).unwrap();
    let first = song_bytes(96000 / 10 * 6 + 6 * 5);
    let mut source = MemorySource::new(first.clone());
    source.ends = false;
    while source.remaining() > 0 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    // A 16-bit song at the same rate stays on it, padded; no SET_INTERFACE in between.
    let format = output.configure(song(96000, 16, 2)).unwrap().clone();
    assert_eq!((format.setting.alt_setting, format.setting.padding_bits), (2, 8));
    let second = song_bytes(96000 / 10 * 4);
    let mut source = MemorySource::new(second.clone());
    play_out(&mut output, &mut source);
    let set_alts = output.transport().events.iter().filter(|e| matches!(e, Event::SetAlt { .. })).count();
    assert_eq!(set_alts, 2, "alt 0, then alt 2, once");
    let received = output.transport().received(OUT);
    assert_eq!(&received[..first.len()], &first[..]);
    for (sample, slot) in second.chunks_exact(2).zip(received[first.len()..].chunks_exact(3)) {
        assert_eq!(slot, [0, sample[0], sample[1]]);
    }
}

#[test]
fn a_change_of_rate_closes_the_stream_before_the_clock_moves() {
    let mut output = uac2(no_ramp());
    output.configure(song(44100, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let mut source = MemorySource::new(song_bytes(44100 * 4 / 2));
    play_out(&mut output, &mut source);

    output.configure(song(96000, 24, 2)).unwrap();
    assert_eq!(output.transport().clock_rate(41), 96000);
    assert_eq!(output.transport().alt_setting(1), 2);
    assert!(output.transport().violations.is_empty(), "{:?}", output.transport().violations);
    // A new stream starts silent: it needs its own start.
    let data = song_bytes(96000 * 6 / 4);
    let mut source = MemorySource::new(data.clone());
    let before = output.transport().received(OUT).len();
    output.pump(&mut source, NO_WAIT).unwrap();
    assert_eq!(source.position, 0, "nothing is pulled from the song before start");
    assert!(output.transport().received(OUT)[before..].iter().all(|b| *b == 0));
    assert!(!output.is_bit_perfect());
    output.flush().unwrap();
    let before = output.transport().received(OUT).len();
    output.start(QUIET).unwrap();
    play_out(&mut output, &mut source);
    assert_eq!(&output.transport().received(OUT)[before..before + data.len()], &data[..]);
    // The position counts from the new song.
    assert_eq!(output.stats().frames_played, data.len() as u64 / 6);
}

#[test]
fn an_asynchronous_dac_is_followed_through_its_feedback_and_its_buffer_stays_level() {
    // The DAC's crystal is 300 ppm fast: it plays 44113.23 frames a second.
    let run = |feedback_works: bool| {
        let mut output = uac2(no_ramp());
        output.transport_mut().set_device_rate_millihz(44_113_230);
        if !feedback_works {
            output.transport_mut().feedback_override = Some(vec![0, 0, 0, 0]);
        }
        output.configure(song(44100, 16, 2)).unwrap();
        output.start(QUIET).unwrap();
        // Two minutes of song.
        let mut source = MemorySource::new(song_bytes(44100 * 4 * 120));
        play_out(&mut output, &mut source);
        let fifo = output.transport().fifo_range_frames();
        (fifo, output.stats(), output.device_rate_millihz().unwrap())
    };

    let ((low, high), stats, rate) = run(true);
    assert!(stats.feedback_reports > 1000, "{stats:?}");
    assert!((44_113_000..=44_113_230).contains(&rate), "{rate}");
    // The DAC's buffer never moves by more than the transfers sent before the first report, plus rounding.
    assert!(low > -40 && high < 40, "buffer drifted between {low} and {high} frames");

    // Without feedback the host sends 44100 a second and the DAC runs dry by 13 frames every second.
    let ((low, _), stats, rate) = run(false);
    assert_eq!(stats.feedback_reports, 0);
    assert_eq!(rate, 44_100_000);
    assert!(low < -1500, "{low}");
}

#[test]
fn the_song_is_bit_exact_while_following_feedback() {
    let mut output = uac2(no_ramp());
    output.transport_mut().set_device_rate_millihz(47_990_400); // 200 ppm slow
    output.configure(song(48000, 24, 2)).unwrap();
    output.start(QUIET).unwrap();
    let data = song_bytes(48000 * 6 * 5);
    let mut source = MemorySource::new(data.clone());
    play_out(&mut output, &mut source);
    assert_eq!(&output.transport().received(OUT)[..data.len()], &data[..]);
    // Feedback changes how the frames are spread over packets, never the frames.
    let sizes = output.transport().packet_sizes(OUT);
    assert!(sizes.iter().any(|s| *s == 30), "some packets carry five frames instead of six");
    assert!(sizes.iter().all(|s| *s == 30 || *s == 36));
}

#[test]
fn an_underrun_is_silence_and_never_old_audio() {
    let mut output = uac2(no_ramp());
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let data = song_bytes(48000 * 4);
    let mut source = MemorySource::new(data.clone());
    // A producer that delivers in dribs and drabs, and sometimes nothing at all.
    source.chunk = 4 * 50;
    let mut calls = 0;
    loop {
        calls += 1;
        if calls % 7 == 0 {
            source.starve = 3;
        }
        if output.pump(&mut source, NO_WAIT).unwrap().drained {
            break;
        }
    }
    let stats = output.stats();
    assert!(stats.underruns > 100 && stats.underrun_frames > 0, "{stats:?}");
    assert_eq!(stats.frames_played, 48000);
    // The song has no zero byte, silence is all zero: what is left after dropping the zeros must be the song, each
    // byte once and in order. A repeated or stale buffer would show up here.
    let received = output.transport().received(OUT);
    let music: Vec<u8> = received.iter().copied().filter(|b| *b != 0).collect();
    assert_eq!(music, data);
    assert_eq!(received.len() as u64, (stats.frames_played + stats.silence_frames) * 4);
    // And frames were never split: every run of silence is whole frames, starting on a frame boundary.
    assert!(received.chunks_exact(4).all(|f| f.iter().all(|b| *b == 0) || f.iter().all(|b| *b != 0)));
}

#[test]
fn pause_sends_silence_and_resume_goes_on_where_the_song_was() {
    let mut output = uac2(no_ramp());
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let data = song_bytes(48000 * 4);
    let mut source = MemorySource::new(data.clone());
    for _ in 0..10 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    output.pause();
    let pulled = source.position;
    for _ in 0..50 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    assert_eq!(source.position, pulled, "a paused output pulls nothing");
    assert!(!output.is_bit_perfect());
    let silence = output.stats().silence_frames;
    assert!(silence > 0);
    output.resume().unwrap();
    play_out(&mut output, &mut source);
    let received = output.transport().received(OUT);
    let music: Vec<u8> = received.iter().copied().filter(|b| *b != 0).collect();
    assert_eq!(music, data);
    assert_eq!(output.stats().frames_played, 48000);
}

#[test]
fn a_flush_lets_what_is_queued_play_out_and_accounts_for_every_frame() {
    let mut output = uac2(no_ramp());
    // The host finishes one transfer per pump: the rest stays queued, as on a real bus.
    output.transport_mut().completions_per_reap = 1;
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let mut source = MemorySource::new(song_bytes(48000 * 4));
    for _ in 0..20 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    let before = output.stats();
    assert!(before.frames_in_flight > 0);
    assert_eq!(before.frames_played + before.frames_in_flight, source.position as u64 / 4);
    let taken = source.position;

    let dropped = output.flush().unwrap();
    let after = output.stats();
    assert_eq!((dropped, after.frames_in_flight), (0, 0));
    assert_eq!(after.frames_played, before.frames_played + before.frames_in_flight);
    assert_eq!(source.position, taken, "nothing more of the song was taken for it");
    assert!(!output.transport().events.contains(&Event::CancelAll));
    assert_eq!(output.transport().received(OUT).len() as u64, after.frames_played * 4);
    // It plays on afterwards.
    output.transport_mut().completions_per_reap = usize::MAX;
    play_out(&mut output, &mut source);
    assert_eq!(output.stats().frames_played, 48000);
}

#[test]
fn a_flush_cancels_only_what_the_host_does_not_finish_any_more() {
    let mut output = uac2(no_ramp());
    output.transport_mut().completions_per_reap = 1;
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let mut source = MemorySource::new(song_bytes(48000 * 4));
    for _ in 0..20 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    let before = output.stats();
    output.transport_mut().stuck = true;
    let dropped = output.flush().unwrap();
    let after = output.stats();
    assert_eq!(dropped, before.frames_in_flight);
    assert_eq!((after.frames_in_flight, after.frames_played), (0, before.frames_played), "dropped frames were not played");
    assert_eq!(after.frames_played + after.frames_discarded, source.position as u64 / 4);
    assert_eq!(output.transport().received(OUT).len() as u64, after.frames_played * 4);
    assert!(output.transport().events.contains(&Event::CancelAll));

    // What was cancelled is still in the host's ring: nothing is queued behind it, although the host would take it.
    output.transport_mut().stuck = false;
    let error = output.pump(&mut source, NO_WAIT).unwrap_err();
    assert!(matches!(error, Error::Stalled(_)), "{error:?}");
    assert_eq!(output.transport().queued(), (0, 0));
    // The same format again is a new stream then: a new queue on the endpoint, and it plays on.
    let done = output.transport().events.len();
    output.configure(song(48000, 16, 2)).unwrap();
    let alts = |events: &[Event]| -> Vec<u8> {
        events.iter().filter_map(|e| if let Event::SetAlt { alt, .. } = e { Some(*alt) } else { None }).collect()
    };
    let selected = alts(&output.transport().events[done..]);
    assert!(selected.starts_with(&[0]) && selected.ends_with(&[1]), "{selected:?}");
    output.start(QUIET).unwrap();
    output.transport_mut().completions_per_reap = usize::MAX;
    let rest = source.remaining() as u64 / 4;
    play_out(&mut output, &mut source);
    assert_eq!(output.stats().frames_played, rest);
}

#[test]
fn a_flush_that_played_out_leaves_the_stream_as_it_is() {
    let mut output = uac2(no_ramp());
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let mut source = MemorySource::new(song_bytes(48000 * 4));
    output.pump(&mut source, NO_WAIT).unwrap();
    output.flush().unwrap();
    let done = output.transport().events.len();
    output.configure(song(48000, 16, 2)).unwrap();
    output.pump(&mut source, NO_WAIT).unwrap();
    let events = &output.transport().events[done..];
    assert!(!events.iter().any(|e| matches!(e, Event::SetAlt { .. } | Event::ControlOut(..))), "{events:?}");
}

#[test]
fn the_queue_of_a_high_speed_dac_stays_within_one_piece_of_the_hosts_ring() {
    // Six frames every 125 us. The host finishes nothing: what a pump leaves queued is all there ever is.
    let mut output = uac2(no_ramp());
    output.transport_mut().completions_per_reap = 0;
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let mut source = MemorySource::new(song_bytes(48000 * 4));
    for _ in 0..3 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    assert_eq!(output.transport().queued(), (15, 240), "30 ms, in transfers of 2 ms");
    assert!(output.transport().queued().1 <= MAX_PACKETS_QUEUED);

    // At full speed there is a packet a millisecond, and the queue is as long as asked for.
    let mut output = uac1();
    output.transport_mut().completions_per_reap = 0;
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    output.pump(&mut source, NO_WAIT).unwrap();
    assert_eq!(output.transport().queued(), (12, 48));
}

#[test]
fn a_late_song_is_waited_for_until_half_of_the_short_queue_is_gone_too() {
    let mut output = uac2(no_ramp());
    output.transport_mut().completions_per_reap = 1;
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    // 40 ms of a song that does not end there: the producer is late.
    let mut source = MemorySource::new(song_bytes(48 * 4 * 40));
    source.ends = false;
    let mut lowest = usize::MAX;
    while output.stats().underruns == 0 {
        output.pump(&mut source, NO_WAIT).unwrap();
        lowest = lowest.min(output.transport().queued().0);
    }
    assert_eq!(lowest, 7, "14 of 30 ms were left when silence was put in");
}

#[test]
fn an_endpoint_nothing_comes_back_from_is_reported_and_the_stream_can_be_opened_again() {
    let mut output = uac2(OutputOptions { stall_ms: 30, ..no_ramp() });
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let data = song_bytes(48000 * 4 * 2);
    let mut source = MemorySource::new(data.clone());
    for _ in 0..50 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    output.transport_mut().stuck = true;
    let error = (0..1_000_000).find_map(|_| output.pump(&mut source, NO_WAIT).err()).expect("the stall is noticed");
    assert!(matches!(&error, Error::Stalled(m) if m.contains("15 transfers are queued")), "{error:?}");

    // Stopping cancels what is stuck, and selecting the setting again gives the endpoint a new queue.
    output.stop().unwrap();
    assert_eq!(output.transport().alt_setting(1), 0);
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let from = output.transport().received(OUT).len();
    let rest = source.position;
    play_out(&mut output, &mut source);
    assert_eq!(&output.transport().received(OUT)[from..][..data.len() - rest], &data[rest..]);
    assert!(output.transport().violations.is_empty(), "{:?}", output.transport().violations);
}

#[test]
fn a_slow_host_is_not_a_stalled_one() {
    let mut output = uac2(OutputOptions { stall_ms: 60, ..no_ramp() });
    output.transport_mut().completions_per_reap = 1;
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let mut source = MemorySource::new(song_bytes(48000 * 4));
    for _ in 0..12 {
        std::thread::sleep(Duration::from_millis(20));
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    // Nor is a queue that ran out while nobody pumped, however long that was.
    output.flush().unwrap();
    std::thread::sleep(Duration::from_millis(100));
    output.pump(&mut source, NO_WAIT).unwrap();
    assert!(output.transport().queued().0 > 0);
}

#[test]
fn a_lost_packet_is_a_gap_and_the_song_goes_on() {
    let mut output = uac2(no_ramp());
    output.transport_mut().fail_out_packet(1000);
    output.transport_mut().fail_out_packet(1001);
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let data = song_bytes(48000 * 4);
    let mut source = MemorySource::new(data.clone());
    play_out(&mut output, &mut source);
    let stats = output.stats();
    assert_eq!(stats.lost_packets, 2);
    assert_eq!(stats.frames_played, 48000, "the position moves on over the gap");
    // Two packets of six frames are missing from the wire, and nothing else.
    let received = output.transport().received(OUT);
    let cut = 1000 * 24;
    assert_eq!(&received[..cut], &data[..cut]);
    assert_eq!(&received[cut..data.len() - 48], &data[cut + 48..]);
}

#[test]
fn an_unplugged_dac_ends_the_output_with_an_error_and_closing_is_safe() {
    let mut output = uac2(no_ramp());
    output.transport_mut().disconnect_at_out_packet(5000);
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let mut source = MemorySource::new(song_bytes(48000 * 4 * 2));
    let error = (0..10_000).find_map(|_| output.pump(&mut source, NO_WAIT).err()).expect("the unplug is noticed");
    assert_eq!(error, Error::Transport(TransportError::Disconnected));
    assert_eq!(output.transport().received(OUT).len(), 5000 * 24);
    // Everything afterwards fails the same way or does nothing; none of it panics.
    assert!(output.pump(&mut source, NO_WAIT).is_err());
    assert!(output.set_hardware_volume(-30 * volume::DB).is_err());
    output.close();
    output.close();
}

#[test]
fn a_dac_that_takes_no_packets_at_all_is_reported() {
    let mut output = uac2(no_ramp());
    for packet in 0..20_000 {
        output.transport_mut().fail_out_packet(packet);
    }
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let mut source = MemorySource::new(song_bytes(48000 * 4 * 3));
    let error = (0..10_000).find_map(|_| output.pump(&mut source, NO_WAIT).err()).expect("the dead stream is noticed");
    assert_eq!(error, Error::Stream("the DAC has taken no audio for a second".into()));
    // One second of packets were tried, not three.
    assert!((8000..9000).contains(&output.transport().out_packets_seen()), "{}", output.transport().out_packets_seen());
}

#[test]
fn closing_gives_the_dac_back_to_the_kernel() {
    let mut output = uac2(no_ramp());
    assert!(!output.transport().kernel_holds(0), "open took the control interface from the kernel driver");
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let mut source = MemorySource::new(song_bytes(48000));
    source.ends = false;
    for _ in 0..5 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    output.close();
    let device = output.transport();
    assert_eq!(device.alt_setting(1), 0, "the stream is closed");
    assert!(!device.is_claimed(0) && !device.is_claimed(1));
    assert!(device.kernel_holds(0), "the kernel's driver was asked back");
    assert!(device.violations.is_empty(), "{:?}", device.violations);
    assert_eq!(device.events.last(), Some(&Event::Release { interface: 0, reattach: true }));
    assert!(output.configure(song(48000, 16, 2)).is_err());
}

#[test]
fn without_detaching_the_kernel_driver_the_dac_cannot_be_opened() {
    let raw = uac2_dac(true);
    let options = OutputOptions { detach_kernel_driver: false, ..OutputOptions::default() };
    let result = UsbOutput::open(FakeDevice::new(&raw), &raw, options);
    assert!(matches!(result, Err(Error::Transport(TransportError::Busy))));
}

// ---- volume and the safety rule ----

#[test]
fn the_first_start_puts_a_dac_with_volume_control_at_the_ceiling_before_any_sample() {
    let mut output = uac2(OutputOptions::default());
    output.configure(song(44100, 16, 2)).unwrap();
    let facts = output.safety().unwrap();
    assert!(facts.hardware_volume && facts.hardware_mute);
    assert_eq!(facts.range_db, Some((-127.0, 0.0)));
    assert_eq!(facts.level_at_open_db, Some(0.0), "Android left the DAC at full volume");
    let first = output.first_start().unwrap();
    assert_eq!(first, StartVolume::Hardware { level: volume::FIRST_START_CEILING });

    output.start(first).unwrap();
    assert_eq!(output.transport().volume(10, 0).current, -40 * 256);
    assert_eq!(output.hardware_volume().unwrap().current(), -40 * 256);
    // The volume was set before the first packet of the song left.
    let events = &output.transport().events;
    assert!(!events.iter().any(|e| matches!(e, Event::SubmitOut { .. })));

    // The fade-in is the only stretch that is not bit-perfect.
    let data = song_bytes(44100 * 4);
    let mut source = MemorySource::new(data.clone());
    assert!(!output.is_bit_perfect());
    play_out(&mut output, &mut source);
    assert!(output.is_bit_perfect());
    let received = output.transport().received(OUT);
    let ramp_bytes = 44100 * volume::RAMP_MS as usize / 1000 * 4;
    assert_ne!(&received[..ramp_bytes], &data[..ramp_bytes]);
    assert_eq!(&received[ramp_bytes + 4..data.len()], &data[ramp_bytes + 4..]);
    // It rises from nothing.
    let first_sample = i16::from_le_bytes([received[0], received[1]]);
    assert_eq!(first_sample, 0);
}

#[test]
fn a_dac_already_quieter_than_the_ceiling_is_not_made_louder() {
    let mut output = uac2(OutputOptions::default());
    output.transport_mut().volume_mut(10, 0).current = -60 * 256;
    output.configure(song(44100, 16, 2)).unwrap();
    assert_eq!(output.first_start().unwrap(), StartVolume::Hardware { level: -60 * 256 });
}

#[test]
fn full_scale_needs_the_users_word_and_a_refused_start_sends_no_song() {
    let mut output = uac2(no_ramp());
    output.configure(song(44100, 16, 2)).unwrap();
    let refused = output.start(StartVolume::FullScale { user_accepted: false }).unwrap_err();
    assert!(matches!(refused, Error::Safety(_)), "{refused:?}");
    let mut source = MemorySource::new(song_bytes(44100 * 4));
    for _ in 0..20 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    assert_eq!(source.position, 0);
    assert!(output.transport().received(OUT).iter().all(|b| *b == 0));
    assert_eq!(output.transport().volume(10, 0).current, 0, "and the DAC's volume was not touched");
    // With the user's word it plays, and leaves the DAC's volume alone.
    output.flush().unwrap();
    output.start(StartVolume::FullScale { user_accepted: true }).unwrap();
    play_out(&mut output, &mut source);
    assert_eq!(output.stats().frames_played, 44100);
    assert_eq!(output.transport().volume(10, 0).current, 0);
}

#[test]
fn a_dac_without_volume_control_starts_at_a_low_software_gain_flagged_not_bit_perfect() {
    let raw = uac2_dac(false);
    let device = FakeDevice::new(&raw).with_clock(41, &ALL_RATES, 48000);
    let mut output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
    output.configure(song(48000, 16, 2)).unwrap();
    let facts = output.safety().unwrap();
    assert!(!facts.hardware_volume);
    assert!(facts.why_not.is_some());
    assert!(output.hardware_volume().is_none());

    let first = output.first_start().unwrap();
    assert_eq!(first, StartVolume::Software { gain_db: volume::FIRST_START_SOFTWARE_DB });
    // The hardware route does not exist, and 0 dB is full scale by another name.
    assert!(matches!(output.start(StartVolume::Hardware { level: -40 * 256 }), Err(Error::Safety(_))));
    assert!(matches!(output.start(StartVolume::Software { gain_db: 0.0 }), Err(Error::Safety(_))));
    assert!(matches!(output.start(StartVolume::Software { gain_db: 3.0 }), Err(Error::Safety(_))));

    output.start(first).unwrap();
    // A full-scale square wave: every sample arrives 30 dB down (a factor of 0.0316), within the dither.
    let data: Vec<u8> = (0..48000).flat_map(|i| if i % 2 == 0 { 30000i16 } else { -30000 }.to_le_bytes()).collect();
    let mut source = MemorySource::new(data);
    play_out(&mut output, &mut source);
    assert!(!output.is_bit_perfect());
    let received = output.transport().received(OUT);
    for (i, sample) in received.chunks_exact(2).take(48000).enumerate() {
        let value = i16::from_le_bytes([sample[0], sample[1]]) as i32;
        let expected = if i % 2 == 0 { 949 } else { -949 };
        assert!((value - expected).abs() <= 2, "sample {i}: {value}");
    }

    // The user turns it up: still software, still flagged, until it reaches 0 dB.
    output.set_software_gain(-6.0, 0).unwrap();
    assert!(matches!(output.set_software_gain(1.0, 0), Err(Error::Safety(_))));
}

#[test]
fn a_dac_that_does_not_take_the_volume_it_is_given_does_not_play() {
    let mut output = uac2(no_ramp());
    output.configure(song(44100, 16, 2)).unwrap();
    // The control answers, and stays at 0 dB whatever it is told.
    output.transport_mut().volume_mut(10, 0).min = 0;
    output.transport_mut().volume_mut(10, 0).max = 0;
    let error = output.start(StartVolume::Hardware { level: -40 * 256 }).unwrap_err();
    assert_eq!(error, Error::Volume("the DAC was set to -40.0 dB and reports 0.0 dB".into()));
    let mut source = MemorySource::new(song_bytes(44100 * 4));
    for _ in 0..20 {
        output.pump(&mut source, NO_WAIT).unwrap();
    }
    assert_eq!(source.position, 0, "not one sample of the song was sent");
}

#[test]
fn hardware_volume_follows_requests_within_its_range_and_steps() {
    let mut output = uac2(no_ramp());
    output.configure(song(44100, 16, 2)).unwrap();
    // 1 dB steps: -20.5 dB goes down to -21, never up to -20.
    assert_eq!(output.set_hardware_volume(-20 * 256 - 128).unwrap(), -21 * 256);
    assert_eq!(output.set_hardware_volume(i16::MIN).unwrap(), -127 * 256);
    assert_eq!(output.set_hardware_volume(10 * 256).unwrap(), 0, "no gain above 0 dB");
    output.set_hardware_mute(true).unwrap();
    assert!(output.transport().volume(10, 0).muted);
    output.set_hardware_mute(false).unwrap();
    assert!(!output.transport().volume(10, 0).muted);
}

// ---- UAC1 and full speed ----

fn uac1() -> UsbOutput<FakeDevice> {
    let raw = uac1_dongle();
    UsbOutput::open(FakeDevice::new(&raw).full_speed(), &raw, no_ramp()).unwrap()
}

#[test]
fn a_full_speed_uac1_dongle_gets_44_and_45_frame_packets_and_the_song_unchanged() {
    let mut output = uac1();
    assert_eq!(output.speed(), (Speed::Full, SpeedSource::Reported));
    let format = output.configure(song(44100, 16, 2)).unwrap().clone();
    assert_eq!((format.setting.alt_setting, format.rate_check), (1, RateCheck::Confirmed));
    assert_eq!(output.transport().endpoint_rate(OUT), Some(44100));
    // UAC1: the setting is selected first, then the rate is set on its endpoint.
    let events = &output.transport().events;
    let open = events.iter().position(|e| *e == Event::SetAlt { interface: 1, alt: 1 }).unwrap();
    let set_rate = events
        .iter()
        .position(|e| {
            *e == Event::ControlOut(
                Setup { request_type: 0x22, request: 0x01, value: 0x0100, index: 0x01 },
                vec![0x44, 0xac, 0x00],
            )
        })
        .unwrap();
    assert!(open < set_rate);

    // Per-channel volume and no master: both channels are set.
    let facts = output.safety().unwrap();
    assert!(facts.hardware_volume);
    output.start(output.first_start().unwrap()).unwrap();
    assert_eq!(output.transport().volume(2, 1).current, -40 * 256);
    assert_eq!(output.transport().volume(2, 2).current, -40 * 256);

    let data = song_bytes(44100 * 4 * 2);
    let mut source = MemorySource::new(data.clone());
    play_out(&mut output, &mut source);
    assert_eq!(&output.transport().received(OUT)[..data.len()], &data[..]);
    let sizes = output.transport().packet_sizes(OUT);
    let cycle = [176, 176, 176, 176, 176, 176, 176, 176, 176, 180];
    assert!(sizes.chunks_exact(10).all(|c| c == cycle), "{:?}", &sizes[..20]);
}

#[test]
fn a_uac1_song_that_only_the_other_setting_carries_goes_there() {
    let mut output = uac1();
    let format = output.configure(song(96000, 24, 2)).unwrap().clone();
    assert_eq!(format.setting.alt_setting, 2);
    assert_eq!(output.transport().endpoint_rate(OUT), Some(96000));
    // 44.1 kHz in 24 bits: no setting has both.
    let error = output.configure(song(44100, 24, 2)).unwrap_err();
    assert_eq!(
        error.to_string(),
        "no setting of this DAC carries 2 ch 24-bit 44100 Hz unchanged: \
         interface 1 setting 1 (2 ch 16-bit): only 16-bit; \
         interface 1 setting 2 (2 ch 24-bit): rate not offered (offers 48000/96000 Hz)"
    );
}

#[test]
fn a_uac1_endpoint_that_will_not_say_its_rate_is_reported_as_unconfirmed() {
    let raw = uac1_dongle();
    let mut device = FakeDevice::new(&raw).full_speed();
    device.endpoint_rate_readable = false;
    let mut output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
    assert_eq!(output.configure(song(48000, 16, 2)).unwrap().rate_check, RateCheck::SetNotReadBack);
    assert_eq!(output.transport().endpoint_rate(OUT), Some(48000));
}

#[test]
fn the_speed_is_worked_out_when_the_host_will_not_tell() {
    // An old kernel: no speed from the host. The DAC answers a device qualifier request, so it is at high speed.
    let raw = uac2_dac(true);
    let mut device = FakeDevice::new(&raw).with_clock(41, &ALL_RATES, 48000);
    device.reported_speed = None;
    let mut output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
    assert_eq!(output.speed(), (Speed::High, SpeedSource::Inferred));
    output.configure(song(48000, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    let mut source = MemorySource::new(song_bytes(48000 * 4 / 10));
    play_out(&mut output, &mut source);
    assert!(output.transport().packet_sizes(OUT).iter().all(|s| *s == 24), "six frames every microframe");

    // A USB 1.1 dongle is at full speed without asking.
    let raw = uac1_dongle();
    let mut device = FakeDevice::new(&raw).full_speed();
    device.reported_speed = None;
    let output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
    assert_eq!(output.speed(), (Speed::Full, SpeedSource::Inferred));
}

#[test]
fn the_settings_of_a_dac_can_be_listed_for_a_settings_screen() {
    let mut output = uac2(no_ramp());
    let settings = output.settings();
    assert_eq!(settings.len(), 3);
    assert_eq!(settings.iter().map(|s| s.bit_resolution).collect::<Vec<_>>(), [16, 24, 32]);
    assert!(settings.iter().all(|s| s.rates == ALL_RATES && s.has_feedback && s.channels == 2));
    let mut output = uac1();
    let settings = output.settings();
    assert_eq!(settings[0].rates, [44100, 48000]);
    assert_eq!(settings[1].rates, [48000, 96000]);
}

#[test]
fn calls_out_of_order_are_errors_and_not_panics() {
    let mut output = uac2(no_ramp());
    let mut source = MemorySource::new(song_bytes(400));
    assert!(matches!(output.pump(&mut source, NO_WAIT), Err(Error::State(_))));
    assert!(matches!(output.start(QUIET), Err(Error::State(_))));
    assert!(matches!(output.resume(), Err(Error::State(_))));
    assert!(matches!(output.safety(), Err(Error::State(_))));
    assert_eq!(output.flush().unwrap(), 0);
    output.stop().unwrap();
    output.configure(song(48000, 16, 2)).unwrap();
    assert!(matches!(output.resume(), Err(Error::State(_))), "resume before any start");
}

#[test]
fn a_volume_control_that_cannot_go_quiet_enough_does_not_make_a_first_start_safe() {
    let raw = uac2_dac(true);
    let mut device = FakeDevice::new(&raw).with_clock(41, &ALL_RATES, 48000);
    // A control from -20 dB to 0 dB, found at 0 dB.
    device.volume_mut(10, 0).min = -20 * 256;
    let mut output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
    output.configure(song(48000, 16, 2)).unwrap();
    let facts = output.safety().unwrap();
    assert!(facts.hardware_volume);
    assert_eq!(facts.range_db, Some((-20.0, 0.0)));
    // The first start is the software one, as on a DAC with no control.
    assert_eq!(output.first_start().unwrap(), StartVolume::Software { gain_db: volume::FIRST_START_SOFTWARE_DB });
    // Asking the hardware for -40 dB would leave it at -20 dB: refused, and nothing of the song is sent.
    let error = output.start(StartVolume::Hardware { level: -40 * 256 }).unwrap_err();
    assert_eq!(
        error,
        Error::Safety("the DAC's quietest level is -20.0 dB, above the -40.0 dB this start asked for".into())
    );
    let mut source = MemorySource::new(song_bytes(48000 * 4 / 10));
    output.pump(&mut source, NO_WAIT).unwrap();
    assert_eq!(source.position, 0);
    // A level it has is fine.
    output.flush().unwrap();
    output.start(StartVolume::Hardware { level: -20 * 256 }).unwrap();
    play_out(&mut output, &mut source);
    assert!(output.is_bit_perfect());
}

#[test]
fn gain_above_0_db_in_the_dac_is_not_offered_and_odd_ranges_are_survived() {
    let raw = uac2_dac(true);
    let mut device = FakeDevice::new(&raw).with_clock(41, &ALL_RATES, 48000);
    // -60 dB to +12 dB in steps the device reports as 0, found at +12 dB.
    *device.volume_mut(10, 0) =
        stash_usbaudio::fake::FakeVolume::new(-60 * 256, 12 * 256, 0, 12 * 256);
    let mut output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
    output.configure(song(48000, 16, 2)).unwrap();
    let facts = output.safety().unwrap();
    assert_eq!(facts.range_db, Some((-60.0, 0.0)));
    assert_eq!(facts.level_at_open_db, Some(12.0));
    assert_eq!(output.set_hardware_volume(6 * 256).unwrap(), 0);
    assert_eq!(output.first_start().unwrap(), StartVolume::Hardware { level: volume::FIRST_START_CEILING });

    // A control whose range makes no sense (minimum above maximum) is no volume control.
    let mut device = FakeDevice::new(&raw).with_clock(41, &ALL_RATES, 48000);
    device.volume_mut(10, 0).min = 0;
    device.volume_mut(10, 0).max = -10 * 256;
    let mut output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
    output.configure(song(48000, 16, 2)).unwrap();
    let facts = output.safety().unwrap();
    assert!(!facts.hardware_volume);
    assert!(facts.why_not.unwrap().contains("impossible volume range"));
    assert_eq!(output.first_start().unwrap(), StartVolume::Software { gain_db: volume::FIRST_START_SOFTWARE_DB });
}

/// The descriptors of a generic USB-C headphone adapter (001f:0b21 "USB Audio"), as read on a Pixel 5 on 2026-12-21:
/// UAC1 at full speed, one playback setting (48 kHz, 16-bit) and a microphone.
#[rustfmt::skip]
const ADAPTER_001F_0B21: [u8; 236] = [
    0x12, 0x01, 0x00, 0x02, 0x00, 0x00, 0x00, 0x40, 0x1f, 0x00, 0x21, 0x0b, 0x00, 0x01, 0x01, 0x02, 0x03, 0x01, 0x09, 0x02,
    0xda, 0x00, 0x04, 0x01, 0x00, 0x80, 0x32, 0x09, 0x04, 0x00, 0x00, 0x00, 0x01, 0x01, 0x00, 0x00, 0x0a, 0x24, 0x01, 0x00,
    0x01, 0x47, 0x00, 0x02, 0x01, 0x02, 0x0c, 0x24, 0x02, 0x01, 0x01, 0x01, 0x00, 0x02, 0x03, 0x00, 0x00, 0x00, 0x0a, 0x24,
    0x06, 0x02, 0x01, 0x01, 0x03, 0x00, 0x00, 0x00, 0x09, 0x24, 0x03, 0x03, 0x01, 0x03, 0x00, 0x02, 0x00, 0x0c, 0x24, 0x02,
    0x04, 0x01, 0x02, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x09, 0x24, 0x06, 0x05, 0x04, 0x01, 0x03, 0x00, 0x00, 0x09, 0x24,
    0x03, 0x06, 0x01, 0x01, 0x00, 0x05, 0x00, 0x09, 0x04, 0x01, 0x00, 0x00, 0x01, 0x02, 0x00, 0x00, 0x09, 0x04, 0x01, 0x01,
    0x01, 0x01, 0x02, 0x00, 0x00, 0x07, 0x24, 0x01, 0x01, 0x01, 0x01, 0x00, 0x0b, 0x24, 0x02, 0x01, 0x02, 0x02, 0x10, 0x01,
    0x80, 0xbb, 0x00, 0x09, 0x05, 0x03, 0x09, 0x80, 0x01, 0x01, 0x00, 0x00, 0x07, 0x25, 0x01, 0x01, 0x01, 0x01, 0x00, 0x09,
    0x04, 0x02, 0x00, 0x00, 0x01, 0x02, 0x00, 0x00, 0x09, 0x04, 0x02, 0x01, 0x01, 0x01, 0x02, 0x00, 0x00, 0x07, 0x24, 0x01,
    0x06, 0x01, 0x01, 0x00, 0x0b, 0x24, 0x02, 0x01, 0x01, 0x02, 0x10, 0x01, 0x80, 0xbb, 0x00, 0x09, 0x05, 0x83, 0x05, 0xd0,
    0x00, 0x01, 0x00, 0x00, 0x07, 0x25, 0x01, 0x01, 0x00, 0x00, 0x00, 0x09, 0x04, 0x03, 0x00, 0x01, 0x03, 0x00, 0x00, 0x00,
    0x09, 0x21, 0x01, 0x02, 0x00, 0x01, 0x22, 0x36, 0x00, 0x07, 0x05, 0x82, 0x03, 0x10, 0x00, 0x01,
];

#[test]
fn a_dac_whose_loudest_level_claims_to_be_inaudible_is_not_believed() {
    // That adapter answers MIN 0x8000, MAX 0x80ff, RES 1 and is found at MAX: 256 steps counted up from the bottom of
    // the scale. Read as decibels its FULL volume is "-127 dB", and music through Android was loud at that setting.
    let raw = ADAPTER_001F_0B21;
    let mut device = FakeDevice::new(&raw).full_speed();
    *device.volume_mut(2, 0) =
        stash_usbaudio::fake::FakeVolume::new(-32768, -32513, 1, -32513);
    let mut output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
    output.configure(song(48000, 16, 2)).unwrap();
    let facts = output.safety().unwrap();
    assert!(!facts.hardware_volume, "{facts:?}");
    assert_eq!(
        facts.why_not.as_deref(),
        Some("the DAC calls its loudest level -127.0 dB (range -128.0 to -127.0 dB): its volume figures cannot be believed")
    );
    // So it starts as a DAC without a volume control, and none of its levels passes for a quiet one.
    assert_eq!(output.first_start().unwrap(), StartVolume::Software { gain_db: volume::FIRST_START_SOFTWARE_DB });
    assert!(matches!(output.start(StartVolume::Hardware { level: -32513 }), Err(Error::Safety(_))));
    assert!(matches!(output.start(StartVolume::Software { gain_db: 0.0 }), Err(Error::Safety(_))));
    output.start(output.first_start().unwrap()).unwrap();
    assert_eq!(output.transport().volume(2, 0).current, -32513, "its volume control was left alone");
    assert!(!output.is_bit_perfect());
}

#[test]
fn a_first_start_is_40_db_below_the_dacs_own_loudest_level_too() {
    let raw = uac2_dac(true);
    let start = |min: i16, max: i16| {
        let mut device = FakeDevice::new(&raw).with_clock(41, &ALL_RATES, 48000);
        *device.volume_mut(10, 0) =
            stash_usbaudio::fake::FakeVolume::new(min * 256, max * 256, 256, max * 256);
        let mut output = UsbOutput::open(device, &raw, no_ramp()).unwrap();
        output.configure(song(48000, 16, 2)).unwrap();
        output.first_start().unwrap()
    };
    let software = StartVolume::Software { gain_db: volume::FIRST_START_SOFTWARE_DB };
    // Its loudest is called -20 dB: -40 dB would be only 20 dB down from there.
    assert_eq!(start(-100, -20), StartVolume::Hardware { level: -60 * 256 });
    // It cannot go 40 dB below its own loudest: software, although -45 dB is under the ceiling.
    assert_eq!(start(-45, -35), software);
    // From the ceiling down, the scale is not in decibels at all.
    assert_eq!(start(-100, -40), software);
    assert_eq!(start(-100, 0), StartVolume::Hardware { level: volume::FIRST_START_CEILING });
}

#[test]
fn a_dac_is_handed_back_at_the_volume_it_was_found_at() {
    // Its two channels were found at different levels, and two songs were played.
    let mut output = uac1();
    output.transport_mut().volume_mut(2, 1).current = -3 * 256;
    output.transport_mut().volume_mut(2, 2).current = -5 * 256;
    for rate in [44100, 48000] {
        output.configure(song(rate, 16, 2)).unwrap();
        output.start(output.first_start().unwrap()).unwrap();
        play_out(&mut output, &mut MemorySource::new(song_bytes(rate as usize * 4 / 10)));
        assert_eq!(output.transport().volume(2, 1).current, -40 * 256);
        output.stop().unwrap();
        assert_eq!(output.transport().volume(2, 1).current, -40 * 256, "quiet for as long as the driver has it");
    }
    output.close();
    assert_eq!(output.transport().volume(2, 1).current, -3 * 256);
    assert_eq!(output.transport().volume(2, 2).current, -5 * 256);
    // Only once the stream was at its idle setting, and while the control interface was still held.
    let events = &output.transport().events;
    let put_back = events
        .iter()
        .position(|e| matches!(e, Event::ControlOut(s, data) if s.value == 0x0201 && *data == (-3i16 * 256).to_le_bytes()))
        .expect("the volume is put back");
    let idle = events.iter().rposition(|e| *e == Event::SetAlt { interface: 1, alt: 0 }).unwrap();
    assert!(idle < put_back, "{events:?}");
    assert!(output.transport().violations.is_empty(), "{:?}", output.transport().violations);
}

#[test]
fn a_volume_the_driver_never_set_is_not_written_at_all() {
    let mut output = uac1();
    output.configure(song(44100, 16, 2)).unwrap();
    output.start(StartVolume::Software { gain_db: -30.0 }).unwrap();
    play_out(&mut output, &mut MemorySource::new(song_bytes(4410 * 4)));
    output.close();
    let volume_writes = output.transport().events.iter();
    assert_eq!(volume_writes.filter(|e| matches!(e, Event::ControlOut(s, _) if s.value >> 8 == 0x02)).count(), 0);
}

#[test]
fn a_dac_found_silent_stays_at_its_quietest_on_a_first_start() {
    let mut output = uac2(no_ramp());
    // 0x8000: the value that means silence.
    output.transport_mut().volume_mut(10, 0).current = i16::MIN;
    output.configure(song(48000, 16, 2)).unwrap();
    assert_eq!(output.first_start().unwrap(), StartVolume::Hardware { level: -127 * 256 });
}

#[test]
fn the_dac_can_be_asked_which_rate_it_is_at() {
    // UAC2: the clock source of the stream in use answers.
    let mut output = uac2(no_ramp());
    assert_eq!(output.read_device_rate(), Err(Error::State("the output is not configured")));
    output.configure(song(44100, 16, 2)).unwrap();
    assert_eq!(output.read_device_rate(), Ok(Some(44100)));
    // Asked, not remembered: a clock that moved by itself is seen.
    output.transport_mut().clock_mut(41).current = 48000;
    assert_eq!(output.read_device_rate(), Ok(Some(48000)));

    // UAC1: the endpoint answers, or the device has nothing to say.
    let mut output = uac1();
    output.configure(song(48000, 16, 2)).unwrap();
    assert_eq!(output.read_device_rate(), Ok(Some(48000)));
    output.transport_mut().endpoint_rate_readable = false;
    assert_eq!(output.read_device_rate(), Ok(None));
    output.transport_mut().unplug();
    assert_eq!(output.read_device_rate(), Err(Error::Transport(TransportError::Disconnected)));
}

#[test]
fn the_clocks_are_listed_as_the_device_answered() {
    let mut output = uac2(no_ramp());
    let clocks = output.clocks().entries().to_vec();
    assert_eq!(clocks.len(), 1);
    // The terminal names selector 40; the rates are those of source 41 behind it.
    assert_eq!((clocks[0].control_interface, clocks[0].terminal_clock), (0, 40));
    let rates = clocks[0].rates.as_ref().unwrap();
    assert_eq!((rates.source, rates.current), (41, Some(48000)));
    assert_eq!(rates.discrete(), ALL_RATES);
    // A UAC1 device has no clock entities.
    assert!(uac1().clocks().entries().is_empty());
}

#[test]
fn every_setting_gets_a_verdict_for_a_song_and_choosing_agrees_with_it() {
    let mut output = uac2(no_ramp());
    let clocks = output.clocks().clone();
    let (speed, _) = output.speed();
    let verdicts = stash_usbaudio::format::survey(output.configuration(), song(96000, 24, 2), speed, &clocks);
    assert_eq!(verdicts.len(), 3, "one verdict per playback setting, in descriptor order");
    assert_eq!(verdicts.iter().map(|(o, _)| o.alt_setting).collect::<Vec<_>>(), [1, 2, 3]);
    assert_eq!(verdicts[0].1.as_ref().unwrap_err().to_string(), "only 16-bit");
    assert_eq!(verdicts[1].1.as_ref().unwrap().padding_bits, 0);
    assert_eq!(verdicts[2].1.as_ref().unwrap().padding_bits, 8);
    // What is chosen is the best of the settings that got a candidate.
    assert_eq!(output.configure(song(96000, 24, 2)).unwrap().setting, *verdicts[1].1.as_ref().unwrap());
}

/// The volume control's requests on this DAC: unit 10, channel 0, UAC2.
const GET_RANGE: (u8, u8, u16) = (0xa1, 0x02, 0x0200);
const GET_LEVEL: (u8, u8, u16) = (0xa1, 0x01, 0x0200);

#[test]
fn a_volume_request_refused_once_is_asked_again() {
    for refused in [GET_RANGE, GET_LEVEL] {
        for times in 1..=2 {
            let mut output = uac2(no_ramp());
            output.transport_mut().stall_once = vec![refused; times];
            output.configure(song(44100, 16, 2)).unwrap();
            assert!(output.transport().stall_once.is_empty(), "the refusals were met");
            assert_eq!(output.safety().unwrap().range_db, Some((-127.0, 0.0)), "{refused:x?} refused {times} times");
        }
    }
}

#[test]
fn a_volume_request_left_unanswered_is_asked_again_once_before_the_music_and_not_during_it() {
    for unanswered in [GET_RANGE, GET_LEVEL] {
        let mut output = uac2(no_ramp());
        output.transport_mut().silent_once = vec![unanswered];
        output.configure(song(44100, 16, 2)).unwrap();
        assert!(output.transport().silent_once.is_empty());
        assert!(output.hardware_volume().is_some(), "{unanswered:x?}");

        // Twice is a DAC that doesn't answer.
        let mut output = uac2(no_ramp());
        output.transport_mut().silent_once = vec![unanswered; 3];
        output.configure(song(44100, 16, 2)).unwrap();
        assert_eq!(output.transport().silent_once.len(), 1);
        assert!(output.hardware_volume().is_none());
    }
    let mut output = uac2(no_ramp());
    output.configure(song(44100, 16, 2)).unwrap();
    output.transport_mut().silent_once = vec![GET_LEVEL; 2];
    assert!(matches!(output.set_hardware_volume(-30 * 256), Err(Error::Volume(_))));
    assert_eq!(output.transport().silent_once.len(), 1, "a second of silence, not two");
}

#[test]
fn a_question_about_the_rate_left_unanswered_once_costs_nothing() {
    // The clock's rates, its present rate, a new one; the last is asked for in every configure().
    for unanswered in [(0xa1, 0x02, 0x0100), (0xa1, 0x01, 0x0100), (0x21, 0x01, 0x0100)] {
        let mut output = uac2(no_ramp());
        output.transport_mut().silent_once = vec![unanswered];
        let format = output.configure(song(44100, 16, 2)).unwrap().clone();
        assert_eq!(format.rate_check, RateCheck::Confirmed);
        assert!(output.transport().silent_once.is_empty(), "{unanswered:x?}");
        assert_eq!(output.transport().clock_rate(41), 44100);
        assert_eq!(output.clocks().entries()[0].rates.as_ref().unwrap().discrete(), ALL_RATES);
    }
    // UAC1 sets it on the endpoint.
    let mut output = uac1();
    output.transport_mut().silent_once = vec![(0x22, 0x01, 0x0100)];
    output.configure(song(44100, 16, 2)).unwrap();
    assert_eq!(output.transport().endpoint_rate(OUT), Some(44100));
    // Twice is an error, and the DAC's other settings, on the same clock, are not tried for it.
    let mut output = uac2(no_ramp());
    output.transport_mut().silent_once = vec![(0x21, 0x01, 0x0100); 2];
    assert!(matches!(output.configure(song(44100, 16, 2)), Err(Error::Clock(_))));
}

/// The same DAC with its clock source or its volume unit described differently: `find` is the descriptor's start.
fn uac2_with(find: &[u8], at: usize, value: u8) -> UsbOutput<FakeDevice> {
    let mut raw = uac2_dac(true);
    let start = raw.windows(find.len()).position(|w| w == find).expect("the descriptor");
    raw[start + at] = value;
    UsbOutput::open(FakeDevice::new(&raw).with_clock(41, &ALL_RATES, 48000), &raw, no_ramp()).unwrap()
}

#[test]
fn only_a_clock_from_outside_is_asked_whether_it_is_valid() {
    let is_valid = |e: &Event| matches!(e, Event::ControlIn(s) if s.value == 0x0200 && s.index == 41 << 8);
    // This DAC's clock is its own: whatever it would say about itself, it plays.
    let mut output = uac2(no_ramp());
    output.transport_mut().clock_mut(41).valid = false;
    output.configure(song(44100, 16, 2)).unwrap();
    assert!(!output.transport().events.iter().any(is_valid));
    // The same clock as an external one (a digital input): with no signal on it nothing would be heard.
    let mut output = uac2_with(&[0x24, 0x0a, 41], 3, 0);
    output.transport_mut().clock_mut(41).valid = false;
    let error = output.configure(song(44100, 16, 2)).unwrap_err();
    assert!(matches!(&error, Error::Clock(m) if m.contains("not valid")), "{error:?}");
    output.transport_mut().clock_mut(41).valid = true;
    output.configure(song(44100, 16, 2)).unwrap();
    assert!(output.transport().events.iter().any(is_valid));
}

const SET_MUTE: (u8, u8, u16) = (0x21, 0x01, 0x0100);

#[test]
fn a_dac_found_muted_is_heard_once_its_level_is_set_and_muted_again_when_it_goes_back() {
    let mut output = uac2(no_ramp());
    output.transport_mut().volume_mut(10, 0).muted = true;
    output.configure(song(44100, 16, 2)).unwrap();
    assert!(output.transport().volume(10, 0).muted, "not before the level is set");
    output.start(QUIET).unwrap();
    assert!(!output.transport().volume(10, 0).muted);
    let sent = |output: &UsbOutput<FakeDevice>, value: u16| {
        let events = output.transport().events.iter();
        events.enumerate().filter(|(_, e)| matches!(e, Event::ControlOut(s, _) if s.value == value)).map(|(i, _)| i).collect::<Vec<_>>()
    };
    let (levels, mutes) = (sent(&output, 0x0200), sent(&output, 0x0100));
    assert_eq!((levels.len(), mutes.len()), (1, 2), "the rate's request has the mute's value, on the clock");
    assert!(levels[0] < mutes[1]);

    // Muted with a button on the DAC since: that is the listener's.
    output.transport_mut().volume_mut(10, 0).muted = true;
    output.configure(song(96000, 24, 2)).unwrap();
    output.start(QUIET).unwrap();
    assert!(output.transport().volume(10, 0).muted);
    output.transport_mut().volume_mut(10, 0).muted = false;
    output.close();
    assert!(output.transport().volume(10, 0).muted, "as it was found");
    assert_eq!(output.transport().volume(10, 0).current, 0);
}

#[test]
fn a_mute_is_lifted_without_a_volume_control_too_and_one_that_was_off_is_left_alone() {
    // The unit can mute, and that is all it can.
    let mut output = uac2_with(&[0x24, 6, 10], 4, 0x03);
    output.transport_mut().volume_mut(10, 0).muted = true;
    output.configure(song(44100, 16, 2)).unwrap();
    assert!(output.hardware_volume().is_none());
    output.start(StartVolume::Software { gain_db: -30.0 }).unwrap();
    assert!(!output.transport().volume(10, 0).muted);

    // The mute of a UAC1 dongle is the master channel's, the volume the channels'.
    let mut output = uac1();
    output.transport_mut().volume_mut(2, 0).muted = true;
    output.configure(song(44100, 16, 2)).unwrap();
    output.start(output.first_start().unwrap()).unwrap();
    assert!(!output.transport().volume(2, 0).muted);

    let mut output = uac1();
    output.configure(song(44100, 16, 2)).unwrap();
    output.start(output.first_start().unwrap()).unwrap();
    output.close();
    let on_the_unit = |e: &&Event| matches!(e, Event::ControlOut(s, _) if s.value >> 8 == 1 && s.index == 2 << 8);
    assert_eq!(output.transport().events.iter().filter(on_the_unit).count(), 0);
}

#[test]
fn a_mute_that_cannot_be_read_or_lifted_is_no_reason_not_to_play() {
    for silent in [vec![(0xa1, 0x01, 0x0100); 9], vec![SET_MUTE; 9]] {
        let mut output = uac2(no_ramp());
        output.transport_mut().volume_mut(10, 0).muted = true;
        output.configure(song(48000, 16, 2)).unwrap(); // at 48 kHz already: the clock is not set
        output.transport_mut().silent_once = silent;
        output.start(QUIET).unwrap();
        let mut source = MemorySource::new(song_bytes(4800 * 4));
        play_out(&mut output, &mut source);
        assert_eq!(output.stats().frames_played, 4800);
        output.transport_mut().silent_once.clear();
        output.close();
        assert!(output.transport().volume(10, 0).muted);
    }
}

#[test]
fn the_volume_control_is_asked_for_once_and_a_later_refusal_takes_nothing_away() {
    let mut output = uac2(no_ramp());
    output.configure(song(44100, 16, 2)).unwrap();
    output.start(QUIET).unwrap();
    output.set_hardware_volume(-25 * volume::DB).unwrap();
    // From here on the DAC answers nothing about its range any more.
    output.transport_mut().stall_once = vec![GET_RANGE; 50];
    output.configure(song(96000, 24, 2)).unwrap();
    let known = output.hardware_volume().expect("the control is still used");
    assert_eq!(known.current(), -25 * 256, "where it was left, not where it was found");
    assert_eq!(output.safety().unwrap().range_db, Some((-127.0, 0.0)));
    output.start(QUIET).unwrap();
    assert_eq!(output.transport().volume(10, 0).current, -20 * 256);
    assert_eq!(output.transport().stall_once.len(), 50, "it was not even asked");
    output.close();
    assert_eq!(output.transport().volume(10, 0).current, 0, "and goes back to where it was found");
}

#[test]
fn a_volume_control_that_never_answered_stays_unused_until_the_dac_is_given_back() {
    let mut output = uac2(no_ramp());
    output.transport_mut().stall_once = vec![GET_RANGE; 3];
    output.configure(song(44100, 16, 2)).unwrap();
    assert!(output.hardware_volume().is_none());
    // It would answer now. But the listener's levels stand for the software gain by now, and where the control is
    // nobody asked: a change in the middle would be a jump.
    output.configure(song(48000, 16, 2)).unwrap();
    assert!(output.hardware_volume().is_none());
}

#[test]
fn a_headset_microphone_is_taken_and_given_back_with_the_rest() {
    let mut output = UsbOutput::open(
        FakeDevice::new(&ADAPTER_001F_0B21).full_speed(),
        &ADAPTER_001F_0B21,
        no_ramp(),
    )
    .unwrap();
    let streams: Vec<u8> = output.configuration().functions[0].streams.iter().map(|s| s.number).collect();
    assert_eq!(streams.len(), 2, "playback and the microphone");
    assert!(streams.iter().all(|s| output.transport().is_claimed(*s)));
    output.configure(song(48000, 16, 2)).unwrap();
    output.close();
    let released: Vec<Event> =
        output.transport().events.iter().filter(|e| matches!(e, Event::Release { .. })).cloned().collect();
    // The kernel's driver is asked back last, on the control interface, when it can have all of them.
    assert_eq!(released.len(), 3);
    assert_eq!(released[2], Event::Release { interface: 0, reattach: true });
    assert!(streams.iter().all(|s| !output.transport().is_claimed(*s)));
}
