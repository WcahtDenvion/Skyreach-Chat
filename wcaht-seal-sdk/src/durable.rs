//! Small on-disk helpers shared by the gateway and the batcher, so a restart or host reboot no
//! longer loses held key shares, queued leaves or published proofs.
//!
//! Everything here is plain files: a whole-file replace for records that change, and an
//! append-only JSON-lines log for things that only ever grow. Files are created readable by the
//! service user only (0600 on Unix): a gateway's record holds key-share envelopes, which are
//! encrypted to the recipient's device but still nobody else's business.

use std::{
    fs,
    io::{self, BufRead, Write},
    path::Path,
};

/// A seal id as it appears in URLs and file names: exactly 64 hex characters. Anything else is
/// refused before it can reach the filesystem (no `..`, no slashes, no surprises).
pub fn valid_seal_id_hex(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit())
}

fn open_private(path: &Path, append: bool) -> io::Result<fs::File> {
    let mut options = fs::OpenOptions::new();
    options.create(true);
    if append {
        options.append(true);
    } else {
        options.write(true).truncate(true);
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    options.open(path)
}

/// Replace `path` with `bytes` so that a crash leaves either the old or the new content, never a
/// torn file: write a sibling temp file, flush it to disk, then rename it over the target.
pub fn write_atomic(path: &Path, bytes: &[u8]) -> io::Result<()> {
    if let Some(dir) = path.parent() {
        fs::create_dir_all(dir)?;
    }
    let tmp = path.with_extension("tmp");
    {
        let mut f = open_private(&tmp, false)?;
        f.write_all(bytes)?;
        f.sync_all()?;
    }
    fs::rename(&tmp, path)
}

/// Append one line (a newline is added) and flush it to disk before returning, so a caller that
/// acknowledges after this call never acknowledges something a power cut could lose.
pub fn append_line(path: &Path, line: &str) -> io::Result<()> {
    if let Some(dir) = path.parent() {
        fs::create_dir_all(dir)?;
    }
    let mut f = open_private(path, true)?;
    let mut buf = Vec::with_capacity(line.len() + 1);
    buf.extend_from_slice(line.as_bytes());
    buf.push(b'\n');
    f.write_all(&buf)?;
    f.sync_data()
}

/// Every complete, non-empty line of a JSON-lines file. A missing file is an empty log. A torn
/// last line (crash mid-append) is returned too; callers skip lines that do not parse.
pub fn read_lines(path: &Path) -> Vec<String> {
    let Ok(f) = fs::File::open(path) else {
        return Vec::new();
    };
    io::BufReader::new(f)
        .lines()
        .map_while(Result::ok)
        .filter(|l| !l.trim().is_empty())
        .collect()
}

/// Remove a file, treating "already gone" as success.
pub fn remove_if_exists(path: &Path) -> io::Result<()> {
    match fs::remove_file(path) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e),
        _ => Ok(()),
    }
}

/// A fresh, empty directory under the system temp dir for a test.
#[cfg(test)]
pub(crate) fn test_dir(name: &str) -> std::path::PathBuf {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let dir = std::env::temp_dir().join(format!("wcaht-seal-{name}-{}-{nanos}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).expect("test dir");
    dir
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn seal_ids_that_could_escape_the_data_dir_are_refused() {
        assert!(valid_seal_id_hex(&"ab".repeat(32)));
        assert!(!valid_seal_id_hex("../../etc/passwd"));
        assert!(!valid_seal_id_hex(&format!("{}/x", "a".repeat(62))));
        assert!(!valid_seal_id_hex(&"a".repeat(63)));
        assert!(!valid_seal_id_hex(&"g".repeat(64)));
    }

    #[test]
    fn atomic_writes_replace_and_appends_survive_a_reopen() {
        let dir = test_dir("durable");
        let rec = dir.join("sub").join("r.json");
        write_atomic(&rec, b"one").unwrap();
        write_atomic(&rec, b"two").unwrap();
        assert_eq!(fs::read(&rec).unwrap(), b"two");
        assert!(!rec.with_extension("tmp").exists());

        let log = dir.join("log.jsonl");
        append_line(&log, "{\"a\":1}").unwrap();
        append_line(&log, "{\"a\":2}").unwrap();
        assert_eq!(read_lines(&log), vec!["{\"a\":1}", "{\"a\":2}"]);
        assert!(read_lines(&dir.join("missing.jsonl")).is_empty());

        remove_if_exists(&rec).unwrap();
        remove_if_exists(&rec).unwrap();
        assert!(!rec.exists());
        let _ = fs::remove_dir_all(&dir);
    }
}
