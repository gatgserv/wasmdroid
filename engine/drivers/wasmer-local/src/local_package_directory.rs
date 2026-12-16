//! Preflight file ranges before WebC's owned reader slices or collects them.
use super::{Context, OperationControl, Result, Tag, ensure};
use std::collections::{BTreeMap, BTreeSet};

fn take<'a>(input: &mut &'a [u8], size: usize) -> Result<&'a [u8]> {
    let (head, rest) = input
        .split_at_checked(size)
        .context("truncated directory metadata")?;
    *input = rest;
    Ok(head)
}
fn number(input: &mut &[u8]) -> Result<usize> {
    Ok(usize::try_from(u64::from_le_bytes(
        take(input, 8)?.try_into()?,
    ))?)
}
fn field<'a>(input: &mut &'a [u8]) -> Result<&'a [u8]> {
    let size = number(input)?;
    take(input, size)
}

pub(super) fn verify(
    mut section: &[u8],
    name: Option<&str>,
    v2: bool,
    control: &OperationControl,
) -> Result<()> {
    if let Some(name) = name {
        ensure!(
            name.len() <= 256 && field(&mut section)? == name.as_bytes(),
            "volume name mismatch"
        );
    }
    let header = field(&mut section)?;
    let data = field(&mut section)?;
    ensure!(
        section.is_empty() && header.len() <= 4 * 1024 * 1024,
        "invalid volume framing or directory size"
    );
    let atoms = name.is_none();
    let limit = if atoms { 257 } else { 65_536 };
    let mut pending = vec![(0usize, 0usize)];
    let mut entries = BTreeMap::new();
    let mut atom_spans = BTreeMap::new();
    while let Some((offset, depth)) = pending.pop() {
        control.check()?;
        ensure!(
            entries.len() < limit && depth <= 32,
            "directory metadata exceeds limit"
        );
        let mut entry = header
            .get(offset..)
            .context("directory offset out of bounds")?;
        let initial = entry.len();
        let tag = take(&mut entry, 1)?[0];
        match tag {
            t if t == Tag::Directory as u8 => {
                ensure!(!atoms || depth == 0, "nested atom directory");
                let mut children = field(&mut entry)?;
                if !v2 {
                    take(&mut children, 56)?;
                }
                let mut names = BTreeSet::new();
                while !children.is_empty() {
                    control.check()?;
                    ensure!(
                        entries.len() + pending.len() + 1 < limit,
                        "directory entry limit exceeded"
                    );
                    let child = number(&mut children)?;
                    if !v2 {
                        take(&mut children, 32)?;
                    }
                    let raw = field(&mut children)?;
                    ensure!(
                        raw.len() <= if atoms { 128 } else { 255 },
                        "entry name exceeds limit"
                    );
                    let name = std::str::from_utf8(raw)?;
                    ensure!(
                        !name.is_empty()
                            && name != "."
                            && name != ".."
                            && !name.contains('/')
                            && names.insert(name),
                        "invalid or duplicate directory name"
                    );
                    pending.push((child, depth + 1));
                }
            }
            t if t == Tag::File as u8 && depth > 0 => {
                let start = number(&mut entry)?;
                let end = number(&mut entry)?;
                ensure!(start <= end && end <= data.len(), "file span out of bounds");
                if atoms && start < end {
                    reserve_span(&mut atom_spans, start, end)?;
                }
                take(&mut entry, if v2 { 32 } else { 56 })?;
            }
            t if t == Tag::Symlink as u8 && !v2 && !atoms && depth > 0 => {
                let target = field(&mut entry)?;
                ensure!(target.len() <= 4096, "symlink target exceeds limit");
                std::str::from_utf8(target)?;
                take(&mut entry, 56)?;
            }
            _ => anyhow::bail!("unexpected directory entry type"),
        }
        let end = offset + (initial - entry.len());
        reserve_span(&mut entries, offset, end)?;
    }
    Ok(())
}

fn reserve_span(spans: &mut BTreeMap<usize, usize>, start: usize, end: usize) -> Result<()> {
    ensure!(
        spans
            .range(..=start)
            .next_back()
            .is_none_or(|(_, prev_end)| *prev_end <= start)
            && spans
                .range(start..)
                .next()
                .is_none_or(|(next, _)| end <= *next),
        "duplicate or overlapping directory/file spans"
    );
    spans.insert(start, end);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn directory_ranges_require_distinct_ordered_entries() {
        let mut spans = BTreeMap::new();
        reserve_span(&mut spans, 16, 32).unwrap();
        reserve_span(&mut spans, 0, 16).unwrap();
        assert!(reserve_span(&mut spans, 4, 20).is_err());
        assert!(reserve_span(&mut spans, 16, 32).is_err());
        reserve_span(&mut spans, 32, 48).unwrap();
    }

    #[test]
    fn length_fields_reject_a_short_length_or_payload() {
        assert!(field(&mut &[0u8; 7][..]).is_err());
        assert!(field(&mut &9u64.to_le_bytes()[..]).is_err());
        assert_eq!(field(&mut &0u64.to_le_bytes()[..]).unwrap().len(), 0);
    }
}
