#[cfg(any(target_os = "android", test))]
mod cache;
#[cfg(any(target_os = "android", test))]
mod plugins;
#[cfg(any(target_os = "android", test))]
mod telegram;
use std::fs::{self, File};
use std::io::{self, Write};
use std::path::Path;

pub fn load(directory: &Path) -> io::Result<String> {
    match fs::read_to_string(directory.join("saved-draft.txt")) {
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(String::new()),
        result => result,
    }
}

// The Activity serializes saves on its UI thread.
pub fn save(directory: &Path, text: &str) -> io::Result<()> {
    let temporary = directory.join("saved-draft.tmp");
    let mut file = File::create(&temporary)?;
    file.write_all(text.as_bytes())?;
    file.sync_all()?;
    drop(file);
    fs::rename(temporary, directory.join("saved-draft.txt"))
}

#[cfg(target_os = "android")]
mod android;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn new_draft_can_be_saved_reopened_replaced_and_cleared() {
        let dir = std::env::temp_dir().join(format!("extera-draft-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        assert_eq!(load(&dir).unwrap(), "");
        for text in ["  Первая строка\n🦀  ", "Замена", ""] {
            save(&dir, text).unwrap();
            assert_eq!(load(&dir).unwrap(), text);
        }
        fs::remove_dir_all(dir).unwrap();
    }
}
