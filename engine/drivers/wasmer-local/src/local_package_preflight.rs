//! Bounded structural checks before WebC allocates its eager index and atom maps.
use anyhow::{Context, Result, ensure};
use shared_buffer::OwnedBuffer;
use std::collections::BTreeMap;
use wasmdroid_engine::operation::OperationControl;
use webc::{
    Container,
    v3::{Index, Span, Tag},
};
#[path = "local_package_directory.rs"]
mod directory;

/// Bound parser work before serde or the WebC reader sees attacker-controlled
/// CBOR. Semantic validity remains the responsibility of those format readers.
fn cbor_item(
    bytes: &[u8],
    cursor: &mut usize,
    depth: usize,
    nodes: &mut usize,
    control: &OperationControl,
) -> Result<()> {
    control.check()?;
    ensure!(
        depth <= 32 && *nodes < 65_536,
        "metadata nesting/item limit exceeded"
    );
    *nodes += 1;
    let first = *bytes.get(*cursor).context("truncated CBOR")?;
    *cursor += 1;
    let major = first >> 5;
    let extra = first & 31;
    let count = match extra {
        0..=23 => Some(extra as u64),
        24..=27 => {
            let length = 1usize << (extra - 24);
            let end = cursor.checked_add(length).context("CBOR length overflow")?;
            let raw = bytes.get(*cursor..end).context("truncated CBOR length")?;
            *cursor = end;
            Some(
                raw.iter()
                    .fold(0u64, |value, byte| (value << 8) | u64::from(*byte)),
            )
        }
        31 if matches!(major, 2..=5) => None,
        _ => anyhow::bail!("invalid CBOR argument"),
    };
    match (major, count) {
        (0 | 1 | 7, Some(_)) => {}
        (2 | 3, Some(length)) => {
            *cursor = cursor
                .checked_add(usize::try_from(length)?)
                .context("CBOR length overflow")?;
            ensure!(*cursor <= bytes.len(), "truncated CBOR string");
        }
        (4 | 5, Some(length)) => {
            let items = length
                .checked_mul(if major == 5 { 2 } else { 1 })
                .context("CBOR item overflow")?;
            ensure!(items <= 65_536, "metadata item limit exceeded");
            for _ in 0..items {
                cbor_item(bytes, cursor, depth + 1, nodes, control)?;
            }
        }
        (6, Some(_)) => cbor_item(bytes, cursor, depth + 1, nodes, control)?,
        (2..=5, None) => {
            let mut children = 0usize;
            while bytes.get(*cursor) != Some(&0xff) {
                if major <= 3 {
                    let next = *bytes.get(*cursor).context("truncated CBOR string")?;
                    ensure!(
                        next >> 5 == major && next & 31 != 31,
                        "invalid CBOR string chunk"
                    );
                }
                cbor_item(bytes, cursor, depth + 1, nodes, control)?;
                children += 1;
            }
            *cursor += 1;
            ensure!(major != 5 || children.is_multiple_of(2), "invalid CBOR map");
        }
        _ => anyhow::bail!("invalid CBOR item"),
    }
    Ok(())
}
pub(super) fn bounded_cbor(bytes: &[u8], control: &OperationControl) -> Result<()> {
    ensure!(
        bytes.len() <= 4 * 1024 * 1024,
        "metadata byte limit exceeded"
    );
    cbor_item(bytes, &mut 0, 0, &mut 0, control)?;
    // Serde maps can silently coalesce repeated names. Check the bounded CBOR
    // value before interpreting the index, manifest or command dictionaries.
    let value: ciborium::Value = ciborium::from_reader(bytes)?;
    let mut pending = vec![&value];
    while let Some(item) = pending.pop() {
        control.check()?;
        match item {
            ciborium::Value::Map(pairs) => {
                let mut names = std::collections::BTreeSet::new();
                for (key, value) in pairs {
                    if let Some(name) = key.as_text() {
                        ensure!(names.insert(name), "duplicate CBOR map name");
                    }
                    pending.push(key);
                    pending.push(value);
                }
            }
            ciborium::Value::Array(values) => pending.extend(values),
            ciborium::Value::Tag(_, child) => pending.push(child),
            _ => {}
        }
    }
    Ok(())
}
pub(super) fn u64_le(bytes: &[u8], start: usize) -> Result<usize> {
    let raw: [u8; 8] = bytes
        .get(start..start.checked_add(8).context("section overflow")?)
        .context("truncated section length")?
        .try_into()?;
    Ok(usize::try_from(u64::from_le_bytes(raw))?)
}

pub(crate) fn inspect_webc(bytes: OwnedBuffer, control: &OperationControl) -> Result<Container> {
    let v2 = match bytes.as_slice().get(..8) {
        Some(b"\0webc002") => true,
        Some(b"\0webc003") => false,
        _ => anyhow::bail!("expected WebC v2 or v3"),
    };
    // Sequential framing prevents an index from pointing into a different
    // section's payload and bypassing preflight metadata limits.
    let mut sections = BTreeMap::new();
    let mut offset = 8usize;
    while offset < bytes.len() {
        control.check()?;
        ensure!(sections.len() < 259, "section count limit exceeded");
        let tag = bytes[offset];
        let header = if v2 || tag == Tag::Index as u8 { 9 } else { 41 };
        let size = u64_le(
            &bytes,
            offset.checked_add(header - 8).context("section overflow")?,
        )?;
        let data = offset.checked_add(header).context("section overflow")?;
        let end = data.checked_add(size).context("section overflow")?;
        ensure!(end <= bytes.len(), "truncated WebC section");
        if matches!(tag, t if t == Tag::Index as u8 || t == Tag::Manifest as u8) {
            bounded_cbor(&bytes[data..end], control)?;
        }
        sections.insert(offset, (tag, end - offset, data, end));
        offset = end;
    }
    let (_, _, start, end) = *sections
        .get(&8)
        .filter(|s| s.0 == Tag::Index as u8)
        .context("missing initial index")?;
    let index: Index = ciborium::from_reader(&bytes[start..end])?;
    ensure!(index.volumes.len() <= 256, "volume count limit exceeded");
    let check_span = |span: Span, tag: Tag| -> Result<(usize, usize)> {
        let &(actual, size, start, end) = sections
            .get(&span.start)
            .context("index points outside a section")?;
        ensure!(
            actual == tag as u8 && size == span.len,
            "index section mismatch"
        );
        Ok((start, end))
    };
    check_span(index.manifest.span, Tag::Manifest)?;
    let (start, end) = check_span(index.atoms.span, Tag::Atoms)?;
    directory::verify(&bytes[start..end], None, v2, control)?;
    let mut used =
        std::collections::BTreeSet::from([8, index.manifest.span.start, index.atoms.span.start]);
    for (name, entry) in &index.volumes {
        let (start, end) = check_span(entry.span, Tag::Volume)?;
        ensure!(used.insert(entry.span.start), "duplicate volume section");
        directory::verify(&bytes[start..end], Some(name), v2, control)?;
    }
    ensure!(
        used.len() == sections.len(),
        "unindexed or duplicate WebC section"
    );
    if v2 {
        Ok(Container::new(webc::v2::read::OwnedReader::parse(bytes)?))
    } else {
        Ok(Container::new(webc::v3::read::OwnedReader::parse(bytes)?))
    }
}
