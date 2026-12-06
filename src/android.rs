use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use std::error::Error;
use std::path::Path;

#[no_mangle]
pub extern "system" fn Java_io_github_sawwik1234_extera_DraftActivity_loadDraft(
    mut env: JNIEnv,
    _: JClass,
    directory: JString,
) -> jstring {
    let result = (|| -> Result<_, Box<dyn Error>> {
        let dir: String = env.get_string(&directory)?.into();
        let text = super::load(Path::new(&dir))?;
        Ok(env.new_string(text)?.into_raw())
    })();
    result.unwrap_or_else(|err| {
        let _ = env.throw_new("java/io/IOException", err.to_string());
        std::ptr::null_mut()
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_sawwik1234_extera_DraftActivity_saveDraft(
    mut env: JNIEnv,
    _: JClass,
    directory: JString,
    value: JString,
) {
    let result = (|| -> Result<(), Box<dyn Error>> {
        let dir: String = env.get_string(&directory)?.into();
        let text: String = env.get_string(&value)?.into();
        Ok(super::save(Path::new(&dir), &text)?)
    })();
    if let Err(err) = result {
        let _ = env.throw_new("java/io/IOException", err.to_string());
    }
}

use crate::telegram::{dispatch, Account, Command};
use std::sync::OnceLock;
use tokio::{
    runtime::Runtime,
    sync::Mutex,
    time::{timeout, Duration},
};

static RUNTIME: OnceLock<Runtime> = OnceLock::new();
static ACCOUNT: Mutex<Option<Account>> = Mutex::const_new(None);

#[no_mangle]
pub extern "system" fn Java_io_github_sawwik1234_extera_Telegram_request(
    mut env: JNIEnv,
    _: JClass,
    directory: JString,
    request: JString,
) -> jstring {
    let run = || -> anyhow::Result<jstring> {
        let directory: String = env.get_string(&directory)?.into();
        let data: String = env.get_string(&request)?.into();
        let cmd: Command = serde_json::from_str(&data)?;
        let seconds = if matches!(cmd, Command::Upload { .. } | Command::Download { .. }) {
            900
        } else {
            45
        };
        if RUNTIME.get().is_none() {
            let rt = tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()?;
            let _ = RUNTIME.set(rt);
        }
        let reply = RUNTIME
            .get()
            .expect("runtime initialized")
            .block_on(async {
                let mut account = ACCOUNT.lock().await;
                timeout(
                    Duration::from_secs(seconds),
                    dispatch(&mut account, Path::new(&directory), cmd),
                )
                .await
                .map_err(|_| {
                    anyhow::anyhow!("Нет ответа Telegram. Обновите чат, чтобы проверить результат.")
                })?
            })?;
        Ok(env.new_string(reply.to_string())?.into_raw())
    };
    let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(run))
        .unwrap_or_else(|_| Err(anyhow::anyhow!("Не удалось обработать запрос")));
    outcome.unwrap_or_else(|err| {
        let _ = env.throw_new("java/io/IOException", err.to_string());
        std::ptr::null_mut()
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_sawwik1234_extera_Telegram_revision(
    _: JNIEnv,
    _: JClass,
) -> jni::sys::jlong {
    crate::telegram::CHANGE.load(std::sync::atomic::Ordering::Relaxed) as i64
}

#[no_mangle]
pub extern "system" fn Java_io_github_sawwik1234_extera_Telegram_cached(
    mut env: JNIEnv,
    _: JClass,
    directory: JString,
    chat: jni::sys::jlong,
) -> jstring {
    let result = (|| -> anyhow::Result<_> {
        let path: String = env.get_string(&directory)?.into();
        let data = crate::cache::read(&crate::cache::file(
            Path::new(&path),
            (chat != 0).then_some(chat),
        ))?;
        Ok(env.new_string(data.to_string())?.into_raw())
    })();
    result.unwrap_or_else(|error| {
        let _ = env.throw_new("java/io/IOException", error.to_string());
        std::ptr::null_mut()
    })
}

#[no_mangle]
pub extern "system" fn Java_io_github_sawwik1234_extera_PluginsActivity_nativeRequest(
    mut env: JNIEnv,
    _: JClass,
    directory: JString,
    command: JString,
) -> jstring {
    let run = || -> anyhow::Result<jstring> {
        let directory: String = env.get_string(&directory)?.into();
        let command: String = env.get_string(&command)?.into();
        let reply = crate::plugins::request(Path::new(&directory), &command)?;
        Ok(env.new_string(reply.to_string())?.into_raw())
    };
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(run))
        .unwrap_or_else(|_| Err(anyhow::anyhow!("Не удалось прочитать плагин")))
        .unwrap_or_else(|error| {
            let _ = env.throw_new("java/io/IOException", error.to_string());
            std::ptr::null_mut()
        })
}
