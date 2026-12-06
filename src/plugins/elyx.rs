use anyhow::{anyhow, ensure, Context, Result};
use serde_json::Value;
use std::collections::BTreeMap;
use std::io::{Cursor, Read};
use zip::ZipArchive;

type Archive<'a> = ZipArchive<Cursor<&'a [u8]>>;
const DOCUMENT_LIMIT: u64 = 256 * 1024;

fn document(archive: &mut Archive<'_>, path: &str) -> Result<Value> {
    let entry = archive
        .by_name(path)
        .with_context(|| format!("В архиве отсутствует {path}"))?;
    ensure!(entry.size() <= DOCUMENT_LIMIT, "Файл {path} слишком велик");
    let mut bytes = Vec::new();
    entry.take(DOCUMENT_LIMIT + 1).read_to_end(&mut bytes)?;
    ensure!(
        (bytes.len() as u64) <= DOCUMENT_LIMIT,
        "Файл {path} слишком велик"
    );
    let text = std::str::from_utf8(&bytes).context("Описание плагина должно быть в UTF-8")?;
    let result = if path.ends_with(".json") {
        serde_json::from_str(text).map_err(anyhow::Error::from)
    } else {
        serde_saphyr::from_str(text).map_err(|e| anyhow!("{e}"))
    };
    result.with_context(|| format!("Не удалось прочитать {path}"))
}

fn root_file(archive: &Archive<'_>, stem: &str) -> Option<String> {
    ["yaml", "yml", "json"]
        .into_iter()
        .map(|ext| format!("{stem}.{ext}"))
        .find(|path| archive.index_for_name(path).is_some())
}

fn display(value: &Value) -> Option<String> {
    match value {
        Value::String(s) => Some(s.clone()),
        Value::Number(n) => Some(n.to_string()),
        Value::Array(values) => Some(
            values
                .iter()
                .filter_map(|v| v.as_str())
                .collect::<Vec<_>>()
                .join(", "),
        ),
        _ => None,
    }
}

fn translation_key(value: &str) -> Option<&str> {
    value.strip_prefix('{')?.strip_suffix('}')
}

// The current Android interface is Russian. Try the matching catalog, then English.
fn translate(archive: &mut Archive<'_>, location: &str, fields: &mut BTreeMap<String, String>) {
    if !["name", "description"]
        .iter()
        .any(|k| fields.get(*k).and_then(|v| translation_key(v)).is_some())
    {
        return;
    }
    let directory = format!("{}/", location.trim_end_matches('/'));
    let mut paths: Vec<String> = archive
        .file_names()
        .filter(|name| {
            (*name == location || name.starts_with(&directory))
                && matches!(
                    name.rsplit_once('.').map(|(_, ext)| ext),
                    Some("json" | "yml" | "yaml")
                )
        })
        .map(str::to_owned)
        .collect();
    paths.sort_unstable();
    for lang in ["ru", "en"] {
        let path = paths.iter().find(|p| {
            p.rsplit('/')
                .next()
                .and_then(|n| n.rsplit_once('.'))
                .is_some_and(|(stem, _)| stem.rsplit('_').next() == Some(lang))
        });
        if let Some(strings) = path.and_then(|path| document(archive, path).ok()) {
            for field in ["name", "description"] {
                if let Some(value) = fields.get_mut(field) {
                    if let Some(text) = translation_key(value)
                        .and_then(|k| strings.get(k))
                        .and_then(Value::as_str)
                    {
                        *value = text.to_owned();
                    }
                }
            }
        }
    }
}

pub(super) fn fields(bytes: &[u8]) -> Result<BTreeMap<String, String>> {
    let mut archive = ZipArchive::new(Cursor::new(bytes)).context("Повреждённый архив Elyx")?;
    ensure!(archive.len() <= 8192, "Слишком много файлов в архиве Elyx");
    let refmap = if let Some(path) = root_file(&archive, "refmap") {
        document(&mut archive, &path)?
    } else {
        Value::Null
    };
    let path = refmap
        .get("metainfo")
        .and_then(Value::as_str)
        .map(str::to_owned)
        .or_else(|| root_file(&archive, "metainfo"))
        .context("В архиве нет описания плагина Elyx")?;
    let meta = document(&mut archive, &path)?;
    let mut fields = BTreeMap::new();
    for (name, value) in meta
        .as_object()
        .context("Некорректное описание плагина Elyx")?
    {
        let key = name.trim_matches('_');
        if super::known_field(&format!("__{key}__")) {
            if let Some(value) = display(value) {
                fields.insert(key.to_owned(), value);
            }
        }
    }
    if let Some(location) = refmap.get("strings").and_then(Value::as_str) {
        translate(&mut archive, location, &mut fields);
    }
    Ok(fields)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;
    use zip::write::SimpleFileOptions;

    fn archive(files: &[(&str, &str)]) -> Vec<u8> {
        let mut writer = zip::ZipWriter::new(Cursor::new(Vec::new()));
        for (path, content) in files {
            writer
                .start_file(*path, SimpleFileOptions::default())
                .unwrap();
            writer.write_all(content.as_bytes()).unwrap();
        }
        writer.finish().unwrap().into_inner()
    }

    #[test]
    fn resolves_refmap_localized_metadata_and_json_fallback() {
        let data = archive(&[
            ("refmap.yml", "metainfo: project/metadata.yaml\nstrings: i18n\n"),
            ("project/metadata.yaml", "id: manifest_test\nname: '{title}'\ndescription: '{info}'\ncategory: [ui, media]\n"),
            ("i18n/ui_en.json", r#"{"title":"Test","info":"About"}"#),
            ("i18n/ui_ru.yml", "title: Тест\n"),
        ]);
        let m = super::super::manifest(&data).unwrap();
        assert_eq!(m.fields["format"], "Elyx");
        assert_eq!(m.fields["name"], "Тест");
        assert_eq!(m.fields["description"], "About");
        assert_eq!(m.fields["category"], "ui, media");
        let fallback = archive(&[(
            "metainfo.json",
            r#"{"id":"plain","name":"Plain","version":2}"#,
        )]);
        assert_eq!(
            super::super::manifest(&fallback).unwrap().fields["version"],
            "2"
        );
    }

    #[test]
    fn rejects_missing_or_oversized_metadata() {
        let bad = archive(&[("refmap.json", r#"{"metainfo":"missing.yaml"}"#)]);
        assert!(fields(&bad).is_err());
        let oversized = " ".repeat(DOCUMENT_LIMIT as usize + 1);
        assert!(fields(&archive(&[("metainfo.yaml", &oversized)])).is_err());
    }
}
