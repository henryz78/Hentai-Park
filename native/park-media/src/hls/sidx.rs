use super::{Error, Result};

#[derive(Debug, Clone, Copy)]
pub(crate) struct TrexDefaults {
    track_id: u32,
    default_sample_duration: u32,
    default_sample_flags: u32,
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct TrackInfo {
    pub(crate) track_id: u32,
    pub(crate) timescale: u32,
    default_sample_duration: u32,
    default_sample_flags: u32,
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct FragmentEntry {
    pub(crate) earliest_presentation_time: u64,
    pub(crate) referenced_size: u32,
    pub(crate) subsegment_duration: u32,
    pub(crate) starts_with_sap: bool,
}

fn read_u32(bytes: &[u8], offset: usize) -> Option<u32> {
    Some(u32::from_be_bytes(
        bytes.get(offset..offset + 4)?.try_into().ok()?,
    ))
}

fn read_i32(bytes: &[u8], offset: usize) -> Option<i32> {
    Some(i32::from_be_bytes(
        bytes.get(offset..offset + 4)?.try_into().ok()?,
    ))
}

fn read_u64(bytes: &[u8], offset: usize) -> Option<u64> {
    Some(u64::from_be_bytes(
        bytes.get(offset..offset + 8)?.try_into().ok()?,
    ))
}

fn iter_boxes(bytes: &[u8]) -> BoxIter<'_> {
    BoxIter { bytes, cursor: 0 }
}

struct BoxIter<'a> {
    bytes: &'a [u8],
    cursor: usize,
}

impl<'a> Iterator for BoxIter<'a> {
    type Item = ([u8; 4], &'a [u8]);

    fn next(&mut self) -> Option<Self::Item> {
        if self.cursor + 8 > self.bytes.len() {
            return None;
        }
        let raw_size = read_u32(self.bytes, self.cursor)? as u64;
        let kind: [u8; 4] = self
            .bytes
            .get(self.cursor + 4..self.cursor + 8)?
            .try_into()
            .ok()?;
        let (header, size) = match raw_size {
            0 => (8usize, self.bytes.len() - self.cursor),
            1 => {
                let large = read_u64(self.bytes, self.cursor + 8)?;
                let size = usize::try_from(large).ok()?;
                (16usize, size)
            }
            n => (8usize, usize::try_from(n).ok()?),
        };
        if size < header || size > self.bytes.len() - self.cursor {
            self.cursor = self.bytes.len();
            return None;
        }
        let start = self.cursor + header;
        let end = self.cursor + size;
        self.cursor = end;
        Some((kind, &self.bytes[start..end]))
    }
}

fn parse_trex(payload: &[u8]) -> Option<TrexDefaults> {
    Some(TrexDefaults {
        track_id: read_u32(payload, 4)?,
        default_sample_duration: read_u32(payload, 12)?,
        default_sample_flags: read_u32(payload, 20)?,
    })
}

fn parse_tkhd_track_id(payload: &[u8]) -> Option<u32> {
    let version = *payload.first()?;
    match version {
        0 => read_u32(payload, 12),
        1 => read_u32(payload, 20),
        _ => None,
    }
}

fn parse_mdhd_timescale(payload: &[u8]) -> Option<u32> {
    let version = *payload.first()?;
    match version {
        0 => read_u32(payload, 12),
        1 => read_u32(payload, 20),
        _ => None,
    }
}

fn parse_hdlr_type(payload: &[u8]) -> Option<[u8; 4]> {
    payload.get(8..12)?.try_into().ok()
}

impl TrackInfo {
    pub(crate) fn from_init(init: &[u8]) -> Option<Self> {
        let moov = iter_boxes(init).find(|(kind, _)| kind == b"moov")?.1;
        let mut defaults = Vec::new();
        let mut first = None;
        let mut video = None;
        for (kind, payload) in iter_boxes(moov) {
            if kind == *b"mvex" {
                for (child, data) in iter_boxes(payload) {
                    if child == *b"trex" {
                        if let Some(trex) = parse_trex(data) {
                            defaults.push(trex);
                        }
                    }
                }
            } else if kind == *b"trak" {
                let mut track_id = None;
                let mut timescale = None;
                let mut handler = None;
                for (child, data) in iter_boxes(payload) {
                    if child == *b"tkhd" {
                        track_id = parse_tkhd_track_id(data);
                    } else if child == *b"mdia" {
                        for (sub, sub_data) in iter_boxes(data) {
                            if sub == *b"mdhd" {
                                timescale = parse_mdhd_timescale(sub_data);
                            } else if sub == *b"hdlr" {
                                handler = parse_hdlr_type(sub_data);
                            }
                        }
                    }
                }
                if let (Some(track_id), Some(timescale)) = (track_id, timescale) {
                    if timescale > 0 {
                        let trex = defaults.iter().find(|t| t.track_id == track_id);
                        let info = Self {
                            track_id,
                            timescale,
                            default_sample_duration: trex.map_or(0, |t| t.default_sample_duration),
                            default_sample_flags: trex.map_or(0, |t| t.default_sample_flags),
                        };
                        if first.is_none() {
                            first = Some(info);
                        }
                        if handler == Some(*b"vide") && video.is_none() {
                            video = Some(info);
                        }
                    }
                }
            }
        }
        video.or(first).map(|mut info| {
            // In case mvex appeared after trak inside moov, backfill defaults.
            if let Some(trex) = defaults.iter().find(|t| t.track_id == info.track_id) {
                info.default_sample_duration = trex.default_sample_duration;
                info.default_sample_flags = trex.default_sample_flags;
            }
            info
        })
    }
}

pub(crate) fn fragment_entry(fragment: &[u8], track: &TrackInfo) -> Option<FragmentEntry> {
    let referenced_size = u32::try_from(fragment.len()).ok()?;
    if referenced_size == 0 || referenced_size >= 0x8000_0000 {
        return None;
    }
    let moof = iter_boxes(fragment).find(|(kind, _)| kind == b"moof")?.1;
    for (kind, traf) in iter_boxes(moof) {
        if kind != *b"traf" {
            continue;
        }
        let mut matches_track = false;
        let mut tfhd_duration = track.default_sample_duration;
        let mut tfhd_flags = track.default_sample_flags;
        let mut decode_time = None;
        let mut total_duration = 0u64;
        let mut first_cts_offset = 0i64;
        let mut first_sample_flags = None;
        let mut saw_sample = false;

        for (child, data) in iter_boxes(traf) {
            match &child {
                b"tfhd" => {
                    let flags = read_u32(data, 0)? & 0x00FF_FFFF;
                    let track_id = read_u32(data, 4)?;
                    if track_id != track.track_id {
                        matches_track = false;
                        break;
                    }
                    matches_track = true;
                    let mut pos = 8;
                    if flags & 0x000001 != 0 {
                        pos += 8;
                    }
                    if flags & 0x000002 != 0 {
                        pos += 4;
                    }
                    if flags & 0x000008 != 0 {
                        tfhd_duration = read_u32(data, pos)?;
                        pos += 4;
                    }
                    if flags & 0x000010 != 0 {
                        pos += 4;
                    }
                    if flags & 0x000020 != 0 {
                        tfhd_flags = read_u32(data, pos)?;
                    }
                }
                b"tfdt" => {
                    let version = *data.first()?;
                    decode_time = match version {
                        0 => Some(u64::from(read_u32(data, 4)?)),
                        1 => read_u64(data, 4),
                        _ => None,
                    };
                }
                b"trun" => {
                    let version = *data.first()?;
                    let flags = read_u32(data, 0)? & 0x00FF_FFFF;
                    let sample_count = read_u32(data, 4)? as usize;
                    let mut pos = 8;
                    if flags & 0x000001 != 0 {
                        pos += 4;
                    }
                    let trun_first_flags = if flags & 0x000004 != 0 {
                        let f = read_u32(data, pos)?;
                        pos += 4;
                        Some(f)
                    } else {
                        None
                    };
                    for i in 0..sample_count {
                        let duration = if flags & 0x000100 != 0 {
                            let d = read_u32(data, pos)?;
                            pos += 4;
                            d
                        } else {
                            tfhd_duration
                        };
                        if flags & 0x000200 != 0 {
                            pos += 4;
                        }
                        let sample_flags = if flags & 0x000400 != 0 {
                            let f = read_u32(data, pos)?;
                            pos += 4;
                            Some(f)
                        } else {
                            None
                        };
                        let cts = if flags & 0x000800 != 0 {
                            let c = if version == 1 {
                                i64::from(read_i32(data, pos)?)
                            } else {
                                i64::from(read_u32(data, pos)?)
                            };
                            pos += 4;
                            c
                        } else {
                            0
                        };
                        if !saw_sample {
                            saw_sample = true;
                            first_cts_offset = cts;
                            first_sample_flags =
                                sample_flags.or(if i == 0 { trun_first_flags } else { None });
                        }
                        total_duration = total_duration.checked_add(u64::from(duration))?;
                    }
                }
                _ => {}
            }
        }
        if matches_track {
            let dts = decode_time?;
            let subsegment_duration = u32::try_from(total_duration).ok()?;
            if subsegment_duration == 0 {
                return None;
            }
            let effective_flags = first_sample_flags.unwrap_or(tfhd_flags);
            let starts_with_sap = (effective_flags & 0x0001_0000) == 0;
            let ept = (i128::from(dts) + i128::from(first_cts_offset)).max(0) as u64;
            return Some(FragmentEntry {
                earliest_presentation_time: ept,
                referenced_size,
                subsegment_duration,
                starts_with_sap,
            });
        }
    }
    None
}

pub(crate) fn build_sidx(track: &TrackInfo, entries: &[FragmentEntry]) -> Result<Vec<u8>> {
    if entries.is_empty() || entries.len() > u16::MAX as usize {
        return Err(Error::Limit);
    }
    let size = u32::try_from(40 + entries.len() * 12).map_err(|_| Error::Limit)?;
    let mut out = Vec::with_capacity(size as usize);
    out.extend_from_slice(&size.to_be_bytes());
    out.extend_from_slice(b"sidx");
    out.extend_from_slice(&[1, 0, 0, 0]); // version 1, flags 0
    out.extend_from_slice(&track.track_id.to_be_bytes());
    out.extend_from_slice(&track.timescale.to_be_bytes());
    out.extend_from_slice(&entries[0].earliest_presentation_time.to_be_bytes());
    out.extend_from_slice(&0u64.to_be_bytes()); // first_offset = 0
    out.extend_from_slice(&0u16.to_be_bytes()); // reserved
    out.extend_from_slice(&(entries.len() as u16).to_be_bytes());
    for entry in entries {
        out.extend_from_slice(&(entry.referenced_size & 0x7FFF_FFFF).to_be_bytes());
        out.extend_from_slice(&entry.subsegment_duration.to_be_bytes());
        let sap = if entry.starts_with_sap {
            (1u32 << 31) | (1u32 << 28)
        } else {
            0
        };
        out.extend_from_slice(&sap.to_be_bytes());
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_box(kind: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(8 + payload.len());
        out.extend_from_slice(&((8 + payload.len()) as u32).to_be_bytes());
        out.extend_from_slice(kind);
        out.extend_from_slice(payload);
        out
    }

    #[test]
    fn parses_init_fragment_and_emits_valid_sidx_v1() {
        let mut tkhd = vec![0u8; 84];
        tkhd[12..16].copy_from_slice(&1u32.to_be_bytes());
        let mut mdhd = vec![0u8; 24];
        mdhd[12..16].copy_from_slice(&90000u32.to_be_bytes());
        let mut hdlr = vec![0u8; 24];
        hdlr[8..12].copy_from_slice(b"vide");
        let mdia = mk_box(b"mdia", &[mk_box(b"mdhd", &mdhd), mk_box(b"hdlr", &hdlr)].concat());
        let trak = mk_box(b"trak", &[mk_box(b"tkhd", &tkhd), mdia].concat());
        let mut trex = vec![0u8; 24];
        trex[4..8].copy_from_slice(&1u32.to_be_bytes());
        trex[12..16].copy_from_slice(&3000u32.to_be_bytes());
        let mvex = mk_box(b"mvex", &mk_box(b"trex", &trex));
        let init = mk_box(b"moov", &[trak, mvex].concat());

        let track = TrackInfo::from_init(&init).expect("track info");
        assert_eq!(track.track_id, 1);
        assert_eq!(track.timescale, 90000);
        assert_eq!(track.default_sample_duration, 3000);

        let mut tfhd = vec![0u8; 8];
        tfhd[4..8].copy_from_slice(&1u32.to_be_bytes());
        let mut tfdt = vec![0u8; 12];
        tfdt[0] = 1;
        tfdt[4..12].copy_from_slice(&9000u64.to_be_bytes());
        let mut trun = vec![0u8; 16];
        trun[0] = 1;
        trun[3] = 0x04; // first_sample_flags
        trun[4..8].copy_from_slice(&30u32.to_be_bytes());
        trun[8..12].copy_from_slice(&0x0200_0000u32.to_be_bytes()); // sync sample
        trun.truncate(12);
        let traf = mk_box(
            b"traf",
            &[mk_box(b"tfhd", &tfhd), mk_box(b"tfdt", &tfdt), mk_box(b"trun", &trun)].concat(),
        );
        let moof = mk_box(b"moof", &traf);
        let mdat = mk_box(b"mdat", &[0u8; 64]);
        let frag = [moof, mdat].concat();

        let entry = fragment_entry(&frag, &track).expect("entry");
        assert_eq!(entry.earliest_presentation_time, 9000);
        assert_eq!(entry.subsegment_duration, 90000);
        assert_eq!(entry.referenced_size, frag.len() as u32);
        assert!(entry.starts_with_sap);

        let sidx = build_sidx(&track, &[entry]).expect("sidx");
        assert_eq!(sidx.len(), 52);
        assert_eq!(&sidx[4..8], b"sidx");
        assert_eq!(sidx[8], 1);
        assert_eq!(read_u32(&sidx, 12), Some(1));
        assert_eq!(read_u32(&sidx, 16), Some(90000));
        assert_eq!(read_u64(&sidx, 20), Some(9000));
        assert_eq!(read_u64(&sidx, 28), Some(0));
        assert_eq!(u16::from_be_bytes([sidx[38], sidx[39]]), 1);
        assert_eq!(read_u32(&sidx, 40), Some(frag.len() as u32));
        assert_eq!(read_u32(&sidx, 44), Some(90000));
        assert_eq!(read_u32(&sidx, 48), Some((1 << 31) | (1 << 28)));
    }
}
