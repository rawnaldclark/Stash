//! Shared by the integration tests: `lsusb -v` text back into raw descriptor bytes, a synthetic DAC, and a PCM source.

#![allow(dead_code)]

use stash_usbaudio::output::PcmSource;

/// Turns the text `lsusb -v` prints for one device back into the bytes it was printed from: the device descriptor
/// followed by each configuration, which is what Android's `UsbDeviceConnection.getRawDescriptors()` returns.
///
/// lsusb prints every field of every descriptor in wire order, so the bytes can be rebuilt field by field. A field's
/// width comes from its name (USB's own naming: `b` one byte, `w` and `wa` two, `t` three, `d` four, `i` and `ba`
/// one, `bcd` and `id` two) and, for bitmaps (`bm`), from the number of hex digits printed, or from `bLength` when
/// lsusb printed the bitmap in decimal. Every rebuilt descriptor is checked
/// against its own `bLength`, and every configuration against its `wTotalLength`: a field read at the wrong width
/// or a dump cut short fails here, loudly, and never reaches a parser test as wrong bytes.
///
/// Left out, as the raw descriptors leave them out: the device qualifier, the BOS descriptor, hub descriptors and the
/// device status, which lsusb fetches with separate requests.
pub fn lsusb_to_raw(text: &str) -> Vec<u8> {
    let mut out: Vec<u8> = Vec::new();
    let mut fields: Vec<Field> = Vec::new();
    let mut skipping = false;
    let mut line_of_block = 0;

    for (number, raw_line) in text.lines().enumerate() {
        let line = raw_line.trim_end();
        let trimmed = line.trim_start();
        if trimmed.is_empty() {
            continue;
        }
        // Blocks lsusb fetches on its own, outside the descriptor chain.
        let top_level = line.len() - trimmed.len() == 0;
        if top_level
            && ["Device Qualifier", "Binary Object Store", "Device Status", "Hub Descriptor", "Hub Port Status"]
                .iter()
                .any(|h| trimmed.starts_with(h))
        {
            flush(&mut fields, &mut out, line_of_block);
            skipping = true;
            continue;
        }
        if top_level && (trimmed.starts_with("Device Descriptor") || trimmed.starts_with("Bus ")) {
            flush(&mut fields, &mut out, line_of_block);
            skipping = false;
            continue;
        }
        if skipping {
            continue;
        }
        // Descriptors lsusb does not know are printed as their bytes.
        for marker in ["** UNRECOGNIZED:", "INTERFACE CLASS:", "ENDPOINT CLASS:"] {
            if let Some(rest) = trimmed.strip_prefix(marker) {
                flush(&mut fields, &mut out, line_of_block);
                let bytes: Vec<u8> = rest
                    .split_whitespace()
                    .map(|b| u8::from_str_radix(b, 16).unwrap_or_else(|_| panic!("line {}: bad byte {b:?}", number + 1)))
                    .collect();
                assert_eq!(bytes.first().copied(), Some(bytes.len() as u8), "line {}: raw descriptor length", number + 1);
                out.extend(bytes);
            }
        }
        let Some((name, value)) = split_field(trimmed) else { continue };
        if name == "bLength" {
            flush(&mut fields, &mut out, line_of_block);
            line_of_block = number + 1;
        }
        if fields.is_empty() && name != "bLength" {
            // A field outside any descriptor (the "Device Status: 0x0000" kind of line).
            continue;
        }
        fields.push(Field::read(&name, value, number + 1));
    }
    flush(&mut fields, &mut out, line_of_block);
    check_total_lengths(&out);
    out
}

struct Field {
    name: String,
    value: u64,
    width: usize,
    /// A bitmap printed without hex digits to go by: its width may be corrected from `bLength`.
    flexible: bool,
}

impl Field {
    fn read(name: &str, value: &str, line: usize) -> Self {
        let fail = || -> ! { panic!("line {line}: cannot read {name} = {value:?}") };
        if name == "MaxPower" || name == "bMaxPower" {
            let milliamps: u64 = value.trim_end_matches("mA").parse().unwrap_or_else(|_| fail());
            return Self { name: name.into(), value: milliamps / 2, width: 1, flexible: false };
        }
        if name.starts_with("bcd") {
            let (major, minor) = value.split_once('.').unwrap_or_else(|| fail());
            let major = u64::from_str_radix(major, 16).unwrap_or_else(|_| fail());
            let minor = u64::from_str_radix(minor, 16).unwrap_or_else(|_| fail());
            return Self { name: name.into(), value: major << 8 | minor, width: 2, flexible: false };
        }
        let (number, hex_digits) = match value.strip_prefix("0x") {
            Some(hex) => (u64::from_str_radix(hex, 16).unwrap_or_else(|_| fail()), Some(hex.len())),
            None => (value.parse().unwrap_or_else(|_| fail()), None),
        };
        let by_digits = hex_digits.map(|d| d.div_ceil(2));
        let (width, flexible) = if name.starts_with("bm") {
            // Printed in hex, the digits give the width. Printed in decimal, bLength has to.
            (by_digits.unwrap_or(1), by_digits.is_none())
        } else if name.starts_with("id") || name.starts_with('w') {
            (2, false)
        } else if name.starts_with('t') {
            (3, false)
        } else if name.starts_with('d') {
            (4, false)
        } else {
            // b..., ba..., i...
            (1, false)
        };
        Self { name: name.into(), value: number, width, flexible }
    }
}

/// `name value` from a line, when the line is a field: lsusb's field names are USB's (a lower-case type prefix and a
/// capital), everything else on a line of its own is commentary ("Transfer Type  Isochronous", "Mute Control").
fn split_field(line: &str) -> Option<(String, &str)> {
    let mut tokens = line.split_whitespace();
    let mut name = tokens.next()?.to_string();
    // "tSamFreq[ 0]" and "bmaControls( 1)" arrive in two tokens.
    if (name.contains('[') && !name.contains(']')) || (name.contains('(') && !name.contains(')')) {
        name.push_str(tokens.next()?);
    }
    let value = tokens.next()?;
    let bare = name.split(['[', '(']).next().unwrap_or("");
    let is_field = bare == "MaxPower"
        || ["bcd", "bma", "bm", "ba", "Ba", "id", "wa", "b", "w", "i", "t", "d"].iter().any(|prefix| {
            bare.strip_prefix(prefix).is_some_and(|rest| rest.starts_with(|c: char| c.is_ascii_uppercase()))
        });
    let is_value = value.starts_with("0x") || value.chars().next().is_some_and(|c| c.is_ascii_digit());
    (is_field && is_value).then_some((name, value))
}

fn flush(fields: &mut Vec<Field>, out: &mut Vec<u8>, line: usize) {
    if fields.is_empty() {
        return;
    }
    let length = fields[0].value as usize;
    let mut total: usize = fields.iter().map(|f| f.width).sum();
    if total != length {
        // Bitmaps printed in decimal, or with digits that do not show their width: when they are the only doubt,
        // bLength settles it (all of a descriptor's bitmaps of one name share one width).
        let flexible: Vec<usize> = fields.iter().enumerate().filter(|(_, f)| f.flexible).map(|(i, _)| i).collect();
        let fixed: usize = total - flexible.iter().map(|i| fields[*i].width).sum::<usize>();
        if !flexible.is_empty() && length > fixed && (length - fixed).is_multiple_of(flexible.len()) {
            let width = (length - fixed) / flexible.len();
            if matches!(width, 1 | 2 | 3 | 4) {
                for i in flexible {
                    fields[i].width = width;
                }
                total = length;
            }
        }
    }
    assert_eq!(
        total,
        length,
        "descriptor at line {line}: bLength is {length} and its fields add up to {total} ({})",
        fields.iter().map(|f| format!("{}:{}", f.name, f.width)).collect::<Vec<_>>().join(" ")
    );
    for field in fields.drain(..) {
        out.extend(&field.value.to_le_bytes()[..field.width]);
    }
}

/// Each configuration's `wTotalLength` must be the bytes up to the next configuration (or the end).
fn check_total_lengths(raw: &[u8]) {
    let mut offset = 0;
    let mut configurations: Vec<(usize, usize)> = Vec::new();
    while offset + 2 <= raw.len() {
        let length = raw[offset] as usize;
        assert!(length >= 2 && offset + length <= raw.len(), "rebuilt chain is broken at byte {offset}");
        if raw[offset + 1] == 2 {
            configurations.push((offset, u16::from_le_bytes([raw[offset + 2], raw[offset + 3]]) as usize));
        }
        offset += length;
    }
    assert!(!configurations.is_empty(), "no configuration descriptor in the dump");
    for (i, (start, total)) in configurations.iter().enumerate() {
        let end = configurations.get(i + 1).map_or(raw.len(), |(next, _)| *next);
        assert_eq!(
            end - start,
            *total,
            "configuration at byte {start}: wTotalLength is {total} and the dump holds {} bytes of it",
            end - start
        );
    }
}

/// Appends a descriptor: its length byte, then `body`.
fn push(raw: &mut Vec<u8>, body: &[u8]) {
    raw.push(body.len() as u8 + 1);
    raw.extend(body);
}

/// A synthetic high-speed UAC2 DAC of the usual XMOS shape, for the engine tests (the parser is tested against real
/// dumps): clock source 41 behind clock selector 40, USB streaming terminal 2, feature unit 10 (master mute and
/// volume), headphone terminal 20; streaming interface 1 with settings 1 (16-bit), 2 (24-bit in 3 bytes) and
/// 3 (32-bit), each with asynchronous endpoint 0x01 and feedback endpoint 0x81.
pub fn uac2_dac(with_feature_unit: bool) -> Vec<u8> {
    let mut raw = Vec::new();
    push(&mut raw, &[1, 0x00, 0x02, 0xef, 0x02, 0x01, 64, 0xb1, 0x20, 0x08, 0x30, 0x00, 0x01, 1, 2, 0, 1]);
    let config_at = raw.len();
    push(&mut raw, &[2, 0, 0, 2, 1, 0, 0x80, 250]);
    push(&mut raw, &[0x0b, 0, 2, 1, 0, 0x20, 0]); // interface association: interfaces 0 and 1
    push(&mut raw, &[4, 0, 0, 0, 1, 1, 0x20, 0]); // audio control interface 0
    push(&mut raw, &[0x24, 1, 0x00, 0x02, 1, 0, 0, 0]); // header, bcdADC 2.00
    push(&mut raw, &[0x24, 0x0a, 41, 3, 0x07, 0, 0]); // clock source 41: frequency read/write, validity read-only
    push(&mut raw, &[0x24, 0x0b, 40, 1, 41, 0x03, 0]); // clock selector 40 with one input: 41
    push(&mut raw, &[0x24, 2, 2, 0x01, 0x01, 0, 40, 2, 3, 0, 0, 0, 0, 0, 0, 0]); // input terminal 2, USB streaming
    let source = if with_feature_unit {
        push(&mut raw, &[0x24, 6, 10, 2, 0x0f, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]); // feature unit 10 from 2
        10
    } else {
        2
    };
    push(&mut raw, &[0x24, 3, 20, 0x02, 0x03, 0, source, 40, 0, 0, 0]); // output terminal 20, headphones
    push(&mut raw, &[4, 1, 0, 0, 1, 2, 0x20, 0]); // streaming interface 1, setting 0
    for (setting, subslot, bits) in [(1u8, 2u8, 16u8), (2, 3, 24), (3, 4, 32)] {
        push(&mut raw, &[4, 1, setting, 2, 1, 2, 0x20, 0]);
        push(&mut raw, &[0x24, 1, 2, 0, 1, 1, 0, 0, 0, 2, 3, 0, 0, 0, 0]); // AS general: terminal 2, PCM, 2 channels
        push(&mut raw, &[0x24, 2, 1, subslot, bits]); // format type I
        push(&mut raw, &[5, 0x01, 0x05, 0x00, 0x04, 1]); // endpoint 1 OUT, asynchronous, 1024 bytes, every microframe
        push(&mut raw, &[0x25, 1, 0, 0, 0, 0, 0]);
        push(&mut raw, &[5, 0x81, 0x11, 0x04, 0x00, 4]); // endpoint 1 IN, feedback, 4 bytes, every 8 microframes
    }
    let total = (raw.len() - config_at) as u16;
    raw[config_at + 2..config_at + 4].copy_from_slice(&total.to_le_bytes());
    raw
}

/// A synthetic full-speed UAC1 dongle: feature unit 2 with per-channel volume and master mute; streaming interface 1
/// with setting 1 (16-bit at 44.1 and 48 kHz) and setting 2 (24-bit at 48 and 96 kHz), adaptive endpoint 0x01 with a
/// sampling frequency control.
pub fn uac1_dongle() -> Vec<u8> {
    let mut raw = Vec::new();
    push(&mut raw, &[1, 0x10, 0x01, 0, 0, 0, 8, 0x8c, 0x0d, 0x0e, 0x01, 0x00, 0x01, 1, 2, 0, 1]);
    let config_at = raw.len();
    push(&mut raw, &[2, 0, 0, 2, 1, 0, 0x80, 50]);
    push(&mut raw, &[4, 0, 0, 0, 1, 1, 0, 0]);
    push(&mut raw, &[0x24, 1, 0x00, 0x01, 40, 0, 1, 1]); // header, bcdADC 1.00, streaming interface 1
    push(&mut raw, &[0x24, 2, 1, 0x01, 0x01, 0, 2, 0x03, 0x00, 0, 0]); // input terminal 1
    push(&mut raw, &[0x24, 6, 2, 1, 1, 0x01, 0x02, 0x02, 0]); // feature unit 2: master mute, channel volume
    push(&mut raw, &[0x24, 3, 3, 0x02, 0x03, 0, 2, 0]); // output terminal 3, headphones
    push(&mut raw, &[4, 1, 0, 0, 1, 2, 0, 0]);
    for (setting, subslot, bits, rates, packet) in
        [(1u8, 2u8, 16u8, [44100u32, 48000], 196u16), (2, 3, 24, [48000, 96000], 582)]
    {
        push(&mut raw, &[4, 1, setting, 1, 1, 2, 0, 0]);
        push(&mut raw, &[0x24, 1, 1, 1, 0x01, 0x00]);
        let mut format = vec![0x24, 2, 1, 2, subslot, bits, 2];
        for rate in rates {
            format.extend(&rate.to_le_bytes()[..3]);
        }
        push(&mut raw, &format);
        let [low, high] = packet.to_le_bytes();
        push(&mut raw, &[5, 0x01, 0x09, low, high, 1, 0, 0]); // endpoint 1 OUT, adaptive
        push(&mut raw, &[0x25, 1, 0x01, 0, 0, 0]); // sampling frequency control
    }
    let total = (raw.len() - config_at) as u16;
    raw[config_at + 2..config_at + 4].copy_from_slice(&total.to_le_bytes());
    raw
}

/// A song in memory. `chunk` limits what one read returns (0: no limit), to play the part of a slow producer.
pub struct MemorySource {
    pub data: Vec<u8>,
    pub position: usize,
    pub chunk: usize,
    /// Reads that return nothing before the next one that returns data: an underrun on demand.
    pub starve: usize,
    pub ends: bool,
}

impl MemorySource {
    pub fn new(data: Vec<u8>) -> Self {
        Self { data, position: 0, chunk: 0, starve: 0, ends: true }
    }

    pub fn remaining(&self) -> usize {
        self.data.len() - self.position
    }
}

impl PcmSource for MemorySource {
    fn read(&mut self, dst: &mut [u8]) -> usize {
        if self.starve > 0 {
            self.starve -= 1;
            return 0;
        }
        let mut n = dst.len().min(self.remaining());
        if self.chunk > 0 {
            n = n.min(self.chunk);
        }
        dst[..n].copy_from_slice(&self.data[self.position..self.position + n]);
        self.position += n;
        n
    }

    fn ended(&self) -> bool {
        self.ends && self.remaining() == 0
    }
}

/// Song bytes with no zero byte among them: on the wire, anything that is not zero is then the song, and anything
/// that is zero is silence or padding the driver put there.
pub fn song_bytes(len: usize) -> Vec<u8> {
    (0..len).map(|i| (i % 255) as u8 + 1).collect()
}
