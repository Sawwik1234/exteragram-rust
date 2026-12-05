// The offline reader and the serialized Telegram worker may run concurrently.
use anyhow::Result;
use serde_json::{json, Value};
use std::path::{Path, PathBuf};
use std::{fs, io, time::Duration};

pub(crate) fn file(dir: &Path, chat: Option<i64>) -> PathBuf {
    dir.join(match chat {
        Some(id) => format!("history-{id}.json"),
        None => "dialogs.json".to_string(),
    })
}

pub(crate) fn store(path: &Path, page: &Value) -> Result<()> {
    let rows = page["items"]
        .as_array()
        .into_iter()
        .flatten()
        .filter(|item| item["restricted"] != true)
        .collect::<Vec<_>>();
    let tmp = path.with_extension("tmp");
    fs::write(
        &tmp,
        serde_json::to_vec(&json!({"items":rows,"more":false}))?,
    )?;
    fs::rename(tmp, path)?;
    Ok(())
}

pub(crate) fn read(path: &Path) -> Result<Value> {
    let empty = || json!({"items":[], "more":false});
    let source = match fs::File::open(path) {
        Ok(source) => source,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(empty()),
        Err(e) => return Err(e.into()),
    };
    if source.metadata()?.modified()?.elapsed().unwrap_or_default() > Duration::from_secs(86400) {
        return Ok(empty());
    }
    Ok(serde_json::from_reader(source)?)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn offline_history_is_replaced_and_skips_restricted_messages() {
        let dir = std::env::temp_dir().join(format!("extera-cache-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let path = file(&dir, Some(-123));
        assert_eq!(read(&path).unwrap()["items"], json!([]));
        store(
            &path,
            &json!({"items":[{"id":1},{"id":2,"restricted":true}],"more":true}),
        )
        .unwrap();
        let saved = read(&path).unwrap();
        assert_eq!(saved, json!({"items":[{"id":1}],"more":false}));
        store(&path, &json!({"items":[{"id":3}]})).unwrap();
        assert_eq!(read(&path).unwrap()["items"], json!([{"id":3}]));
        assert_eq!(read(&file(&dir, None)).unwrap()["items"], json!([]));
        fs::remove_dir_all(dir).unwrap();
    }
}
