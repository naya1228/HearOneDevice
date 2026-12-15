// docs/PROTOCOL.md: 찾기
use std::io::Write;
use std::path::Path;

pub type Key = [u8; 32];

pub fn key_hex(key: &Key) -> String {
    key.iter().map(|b| format!("{b:02x}")).collect()
}

pub fn load_key(dir: &Path) -> Result<Key, String> {
    let path = dir.join("secret");
    if let Ok(bytes) = std::fs::read(&path) {
        if let Ok(key) = Key::try_from(bytes.as_slice()) {
            #[cfg(unix)]
            if let Err(e) = set_unix_mode(&path, 0o600) {
                eprintln!("[auth] secret 파일 권한 설정 실패: {e}");
            }
            return Ok(key);
        }
    }
    let mut key: Key = [0; 32];
    getrandom::fill(&mut key).expect("무작위 값 만들기 실패");
    write_secret(dir, &path, &key)?;
    Ok(key)
}

fn write_secret(dir: &Path, path: &Path, key: &Key) -> Result<(), String> {
    std::fs::create_dir_all(dir).map_err(|e| format!("설정 폴더 생성 실패: {e}"))?;
    #[cfg(unix)]
    set_unix_mode(dir, 0o700).map_err(|e| format!("설정 폴더 권한 설정 실패: {e}"))?;

    let mut opts = std::fs::OpenOptions::new();
    opts.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut file = opts.open(path).map_err(|e| format!("열쇠 파일 열기 실패: {e}"))?;
    file.write_all(key).map_err(|e| format!("열쇠 저장 실패: {e}"))?;
    #[cfg(unix)]
    set_unix_mode(path, 0o600).map_err(|e| format!("열쇠 파일 권한 설정 실패: {e}"))?;
    Ok(())
}

#[cfg(unix)]
fn set_unix_mode(path: &Path, mode: u32) -> std::io::Result<()> {
    use std::os::unix::fs::PermissionsExt;
    std::fs::set_permissions(path, std::fs::Permissions::from_mode(mode))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn creates_and_reloads_key_with_strict_permissions() {
        let dir = std::env::temp_dir().join(format!("hod-key-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);

        let k1 = load_key(&dir).unwrap();
        let k2 = load_key(&dir).unwrap();
        assert_eq!(k1, k2);

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let dir_mode = std::fs::metadata(&dir).unwrap().permissions().mode() & 0o777;
            let file_mode = std::fs::metadata(dir.join("secret")).unwrap().permissions().mode() & 0o777;
            assert_eq!(dir_mode, 0o700);
            assert_eq!(file_mode, 0o600);
        }

        let _ = std::fs::remove_dir_all(&dir);
    }
}
