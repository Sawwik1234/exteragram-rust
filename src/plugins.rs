mod elyx;

use anyhow::{anyhow, bail, ensure, Context, Result};
use rustpython_parser::{ast, lexer::lex, Mode, Parse, StringKind, Tok};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::{BufRead, BufReader, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::Mutex;

const SOURCE_LIMIT: u64 = 8 * 1024 * 1024;
static STORE: Mutex<()> = Mutex::new(());

#[derive(Serialize, Deserialize)]
struct Manifest {
    #[serde(flatten)]
    fields: BTreeMap<String, String>,
    revision: String,
}

fn valid_id(id: &str) -> bool {
    (2..=32).contains(&id.len())
        && id.as_bytes()[0].is_ascii_alphabetic()
        && id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'_' || c == b'-')
}

fn known_field(key: &str) -> bool {
    matches!(
        key,
        "__id__"
            | "__name__"
            | "__description__"
            | "__author__"
            | "__version__"
            | "__icon__"
            | "__requirements__"
            | "__category__"
            | "__min_version__"
            | "__app_version__"
            | "__sdk_version__"
    )
}

fn constant(expr: &ast::Expr) -> Option<String> {
    let ast::Expr::Constant(node) = expr else {
        return None;
    };
    match &node.value {
        ast::Constant::Str(s) => Some(s.clone()),
        ast::Constant::Int(n) => Some(n.to_string()),
        ast::Constant::Float(n) => Some(n.to_string()),
        _ => None,
    }
}

fn read_assignment(fields: &mut BTreeMap<String, String>, statement: &str) {
    let Ok(ast::Stmt::Assign(assign)) = ast::Stmt::parse(statement, "<plugin>") else {
        return;
    };
    let value = match assign.value.as_ref() {
        ast::Expr::List(list) => Some(
            list.elts
                .iter()
                .filter_map(constant)
                .collect::<Vec<_>>()
                .join(","),
        ),
        expr => constant(expr),
    };
    if let Some(value) = value {
        for target in assign.targets {
            if let ast::Expr::Name(name) = target {
                if known_field(name.id.as_str()) {
                    fields.insert(name.id.as_str().trim_matches('_').to_owned(), value.clone());
                }
            }
        }
    }
}

// Read top-level literal declarations. Never evaluate imports, decorators or plugin code.
fn python_fields(source: &str) -> Result<BTreeMap<String, String>> {
    let mut fields = BTreeMap::new();
    let mut indent = 0usize;
    let mut beginning = true;
    let mut start = None;
    let mut nesting = 0usize;
    let mut count = 0usize;
    let source = source.strip_prefix('\u{feff}').unwrap_or(source);
    for token in lex(source, Mode::Module) {
        let (token, range) = token.map_err(|e| anyhow!("Ошибка в файле Python: {}", e.error))?;
        match &token {
            Tok::Indent => {
                indent += 1;
                continue;
            }
            Tok::Dedent => {
                indent = indent.saturating_sub(1);
                continue;
            }
            Tok::Newline | Tok::EndOfFile => {
                if let Some(offset) = start.take() {
                    let end = usize::from(range.start());
                    if end - offset <= 65536 {
                        read_assignment(&mut fields, &source[offset..end]);
                    }
                }
                beginning = true;
                nesting = 0;
                count = 0;
                continue;
            }
            Tok::Name { name } if beginning && indent == 0 && known_field(name) => {
                start = Some(usize::from(range.start()));
            }
            Tok::Name { name } if known_field(name) => {}
            Tok::String {
                kind: StringKind::String | StringKind::RawString | StringKind::Unicode,
                ..
            }
            | Tok::Equal
            | Tok::Comma
            | Tok::Int { .. }
            | Tok::Float { .. } => {}
            Tok::Lpar | Tok::Lsqb => nesting += 1,
            Tok::Rpar | Tok::Rsqb => nesting = nesting.saturating_sub(1),
            _ => start = None,
        }
        count += 1;
        if nesting > 32 || count > 1024 {
            start = None;
        }
        beginning = false;
    }
    Ok(fields)
}

fn manifest(bytes: &[u8]) -> Result<Manifest> {
    let (mut fields, format) = if bytes.starts_with(b"PK\x03\x04") {
        (elyx::fields(bytes)?, "Elyx")
    } else {
        let text = std::str::from_utf8(bytes)
            .context("Ожидается текстовый файл .plugin в UTF-8 или архив Elyx")?;
        (python_fields(text)?, "Python")
    };
    fields.insert("format".into(), format.into());
    let digest = Sha256::digest(bytes);
    let id = fields
        .get("id")
        .context("В описании отсутствует ID плагина")?;
    ensure!(valid_id(id), "ID должен начинаться с латинской буквы и содержать 2–32 символа: буквы, цифры, дефис или подчёркивание");
    ensure!(
        fields.get("name").is_some_and(|s| !s.trim().is_empty()),
        "В описании отсутствует название плагина"
    );
    if let Some(v) = fields.remove("min_version") {
        fields
            .entry("app_version".to_owned())
            .or_insert_with(|| format!(">={v}"));
    }
    Ok(Manifest {
        fields,
        revision: digest.iter().map(|byte| format!("{byte:02x}")).collect(),
    })
}

fn load_source(path: &Path) -> Result<Vec<u8>> {
    let mut source = Vec::new();
    File::open(path)?
        .take(SOURCE_LIMIT + 1)
        .read_to_end(&mut source)?;
    ensure!((source.len() as u64) <= SOURCE_LIMIT, "Файл больше 8 МиБ");
    Ok(source)
}

// The first line holds only metadata. Listing never reads the Python body.
fn stored(path: &Path) -> Result<Option<Manifest>> {
    let file = match File::open(path) {
        Ok(f) => f,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e.into()),
    };
    let mut header = String::new();
    BufReader::new(file).read_line(&mut header)?;
    Ok(Some(serde_json::from_str(&header)?))
}

fn entry_path(dir: &Path, id: &str) -> Result<PathBuf> {
    ensure!(valid_id(id), "Некорректный ID плагина");
    Ok(dir.join(format!("{id}.bundle")))
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "lowercase")]
enum Command {
    List,
    Preview {
        path: PathBuf,
    },
    Import {
        path: PathBuf,
        expected: Option<String>,
    },
    Remove {
        id: String,
        expected: String,
    },
}

pub fn request(directory: &Path, request: &str) -> Result<serde_json::Value> {
    use serde_json::json;
    let cmd = serde_json::from_str::<Command>(request)?;
    let dir = directory.join("plugin-data");
    let _guard = STORE
        .lock()
        .map_err(|_| anyhow!("Хранилище плагинов недоступно"))?;
    fs::create_dir_all(&dir)?;
    match cmd {
        Command::List => {
            let mut list = Vec::new();
            for entry in fs::read_dir(&dir)? {
                let path = entry?.path();
                if path.extension().is_some_and(|ext| ext == "bundle") {
                    if let Some(item) = stored(&path)? {
                        list.push(item);
                    }
                }
            }
            list.sort_by_cached_key(|m| (m.fields["name"].to_lowercase(), m.fields["id"].clone()));
            Ok(json!({"plugins": list}))
        }
        Command::Preview { ref path } | Command::Import { ref path, .. } => {
            let source = load_source(path)?;
            let info = manifest(&source)?;
            let destination = entry_path(&dir, &info.fields["id"])?;
            let previous = stored(&destination)?;
            if let Command::Import { ref expected, .. } = cmd {
                ensure!(
                    previous.as_ref().map(|m| &m.revision) == expected.as_ref(),
                    "Список плагинов изменился. Откройте файл ещё раз"
                );
                let temp = dir.join(".pending");
                let mut out = File::create(&temp)?;
                serde_json::to_writer(&mut out, &info)?;
                out.write_all(b"\n")?;
                out.write_all(&source)?;
                out.sync_all()?;
                drop(out);
                fs::rename(temp, destination)?;
            }
            Ok(json!({"plugin": info, "previous": previous}))
        }
        Command::Remove { id, expected } => {
            let destination = entry_path(&dir, &id)?;
            if let Some(current) = stored(&destination)? {
                if current.revision != expected {
                    bail!("Плагин обновился. Откройте его ещё раз");
                }
                fs::remove_file(destination)?;
            }
            Ok(json!({}))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const SAMPLE: &str = r#"
from base_plugin import BasePlugin
__id__ = "A-test_2"
__name__ = "Демо"
__description__ = (
    "Первая строка\n"
    "вторая строка"
)
__requirements__ = ["one", "two>=2"]
__min_version__ = "12.5"
__author__ = compute_author()

class Demo(BasePlugin):
    __name__ = "Nested"

"""
__id__ = "wrong"
"""
raise RuntimeError('plugin body must never run')
"#;

    #[test]
    fn reads_static_fields_and_ignores_nested_or_dynamic_values() {
        let item = manifest(SAMPLE.as_bytes()).unwrap();
        assert_eq!(item.fields["name"], "Демо");
        assert_eq!(item.fields["id"], "A-test_2");
        assert_eq!(item.fields["description"], "Первая строка\nвторая строка");
        assert_eq!(item.fields["requirements"], "one,two>=2");
        assert_eq!(item.fields["app_version"], ">=12.5");
        assert!(!item.fields.contains_key("author"));
        assert_eq!(
            manifest(format!("{SAMPLE}__app_version__ = '>13'").as_bytes())
                .unwrap()
                .fields["app_version"],
            ">13"
        );
        let text = "\u{feff}__id__ = 'xx'\r\n__name__ = 'Last line'";
        assert_eq!(
            manifest(text.as_bytes()).unwrap().fields["name"],
            "Last line"
        );
        for bad in ["../escape", "a", "_abc", "Код", "x/y"] {
            assert!(manifest(SAMPLE.replace("A-test_2", bad).as_bytes()).is_err());
        }
    }

    #[test]
    fn commits_replaces_and_removes_only_the_previewed_revision() {
        let dir = std::env::temp_dir().join(format!("extera-plugin-tests-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let store = dir.join("app");
        let input = dir.join("demo.plugin");
        let ask = |cmd: serde_json::Value| request(&store, &cmd.to_string());
        fs::write(&input, SAMPLE).unwrap();
        let preview = ask(json!({"op":"preview","path":input})).unwrap();
        assert!(preview["previous"].is_null());
        assert_eq!(ask(json!({"op":"list"})).unwrap()["plugins"], json!([]));
        ask(json!({"op":"import","path":input,"expected":null})).unwrap();
        let rev = &preview["plugin"]["revision"];
        fs::write(&input, SAMPLE.replace("Демо", "Обновление")).unwrap();
        assert!(ask(json!({"op":"import","path":input,"expected":null})).is_err());
        let again = ask(json!({"op":"preview","path":input})).unwrap();
        assert_eq!(again["previous"]["revision"], *rev);
        ask(json!({"op":"import","path":input,"expected":rev})).unwrap();
        assert!(ask(json!({"op":"remove","id":"A-test_2","expected":rev})).is_err());
        let list = ask(json!({"op":"list"})).unwrap();
        assert_eq!(list["plugins"][0]["name"], "Обновление");
        let body = fs::read_to_string(store.join("plugin-data/A-test_2.bundle")).unwrap();
        assert_eq!(
            body.split_once('\n').unwrap().1,
            fs::read_to_string(&input).unwrap()
        );
        assert!(ask(json!({"op":"remove","id":"../../bad","expected":rev})).is_err());
        ask(json!({"op":"remove","id":"A-test_2","expected":list["plugins"][0]["revision"]}))
            .unwrap();
        assert_eq!(ask(json!({"op":"list"})).unwrap()["plugins"], json!([]));
        fs::remove_dir_all(&dir).unwrap();
    }
}
