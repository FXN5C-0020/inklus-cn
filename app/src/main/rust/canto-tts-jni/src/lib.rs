use canto_tts_core::engine::{CantoTts, EngineConfig, SynthControl, SynthRequest};
use jni::objects::{JObject, JString};
use jni::sys::{jboolean, jint, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::path::Path;
use std::sync::{Mutex, OnceLock};

static ENGINE: OnceLock<Mutex<Option<CantoTts>>> = OnceLock::new();

fn engine() -> &'static Mutex<Option<CantoTts>> {
    ENGINE.get_or_init(|| Mutex::new(None))
}

fn java_str(env: &mut JNIEnv<'_>, value: JString<'_>) -> Result<String, String> {
    env.get_string(&value)
        .map(|s| s.into())
        .map_err(|e| e.to_string())
}

fn throw(env: &mut JNIEnv<'_>, message: &str) {
    let _ = env.throw_new("java/lang/IllegalStateException", message);
}

#[no_mangle]
pub extern "system" fn Java_com_inklus_cantonesetranslator_MainActivity_nativeInit(
    mut env: JNIEnv,
    _this: JObject,
    model_dir: JString,
    g2p_dir: JString,
    ort_library: JString,
) -> jint {
    let result = (|| -> Result<(), String> {
        let model_dir = java_str(&mut env, model_dir)?;
        let g2p_dir = java_str(&mut env, g2p_dir)?;
        let ort_library = java_str(&mut env, ort_library)?;
        if !Path::new(&ort_library).is_file() {
            return Err(format!("ONNX Runtime 库不存在：{ort_library}"));
        }
        std::env::set_var("ORT_DYLIB_PATH", &ort_library);
        let mut cfg = EngineConfig::new(model_dir, g2p_dir);
        cfg.threads = 4;
        let loaded = CantoTts::load(&cfg).map_err(|e| e.to_string())?;
        *engine().lock().map_err(|e| e.to_string())? = Some(loaded);
        Ok(())
    })();
    match result {
        Ok(()) => 0,
        Err(e) => {
            throw(&mut env, &e);
            -1
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_inklus_cantonesetranslator_MainActivity_nativeReady(
    _env: JNIEnv,
    _this: JObject,
) -> jboolean {
    if engine().lock().map(|e| e.is_some()).unwrap_or(false) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_com_inklus_cantonesetranslator_MainActivity_nativeShutdown(
    _env: JNIEnv,
    _this: JObject,
) {
    if let Ok(mut guard) = engine().lock() {
        *guard = None;
    }
}

#[no_mangle]
pub extern "system" fn Java_com_inklus_cantonesetranslator_MainActivity_nativeSynthesize(
    mut env: JNIEnv,
    _this: JObject,
    text: JString,
    output_path: JString,
) -> jint {
    let result = (|| -> Result<(), String> {
        let text = java_str(&mut env, text)?;
        let output_path = java_str(&mut env, output_path)?;
        let guard = engine().lock().map_err(|e| e.to_string())?;
        let tts = guard.as_ref().ok_or_else(|| "离线粤语引擎尚未加载".to_string())?;
        let output = tts
            .synthesize(&SynthRequest::new(text), &SynthControl::default())
            .map_err(|e| e.to_string())?;
        output.audio.write_wav(Path::new(&output_path)).map_err(|e| e.to_string())
    })();
    match result {
        Ok(()) => 0,
        Err(e) => {
            throw(&mut env, &e);
            -1
        }
    }
}
