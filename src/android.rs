use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;
use std::error::Error;
use std::path::Path;

#[no_mangle]
pub extern "system" fn Java_io_github_sawwik1234_extera_MainActivity_loadDraft(
    mut env: JNIEnv, _: JClass, directory: JString,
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
pub extern "system" fn Java_io_github_sawwik1234_extera_MainActivity_saveDraft(
    mut env: JNIEnv, _: JClass, directory: JString, value: JString,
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
