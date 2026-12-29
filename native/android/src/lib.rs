//! The functions of the library that the app calls, which has them in `GamePlayer.kt`.

#![cfg(target_os = "android")]

mod app;

use app::{AndroidApp, read_string};
use game::ruffle_core::events::{
    KeyDescriptor, KeyLocation, LogicalKey, MouseButton, MouseWheelDelta, NamedKey, PhysicalKey, PlayerEvent,
    TextControlCode,
};
use game::ruffle_core::external::Value;
use game::{Fetched, Host, Message, Movie, Question, Window};
use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JLongArray, JObject, JObjectArray, JString};
use jni::sys::{jboolean, jdouble, jfloat, jint, jlong, jlongArray};
use ndk::native_window::NativeWindow;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Once};
use url::form_urlencoded;

fn set_up() {
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        android_logger::init_once(
            android_logger::Config::default().with_max_level(log::LevelFilter::Warn).with_tag("GamePlayer"),
        );
        game::set_up();
    });
}

/// The number that the app has for a game. It's valid until `destroy`.
fn host<'a>(handle: jlong) -> &'a Arc<Host> {
    // SAFETY: The app only passes on what `create` has returned, and nothing after `destroy`.
    unsafe { &*(handle as *const Arc<Host>) }
}

fn string(env: &mut JNIEnv, text: &JString) -> String {
    env.get_string(text).map(Into::into).unwrap_or_default()
}

/// Fonts come in lines, each with the index within the file and the path.
fn read_fonts(text: &str) -> Vec<(PathBuf, u32)> {
    let read = |line: &str| line.split_once(' ').and_then(|(index, path)| Some((path.into(), index.parse().ok()?)));
    text.lines().filter_map(read).collect()
}

/// Expects the address, the variables, the element's name, the address of the page, the folder for what the game saves, the
/// fonts, regular and bold, and the folder for data that doesn't have to stay in memory.
#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_create(
    mut env: JNIEnv,
    app: JObject,
    texts: JObjectArray,
    width: jint,
    height: jint,
) -> jlong {
    set_up();
    let mut read = |i| {
        let text = env.get_object_array_element(&texts, i).and_then(|text| read_string(&mut env, text));
        text.ok().flatten().unwrap_or_default()
    };
    let Ok(page) = read(3).parse() else { return 0 };
    let movie = Movie {
        url: read(0),
        parameters: form_urlencoded::parse(read(1).as_bytes()).into_owned().collect(),
        id: read(2),
        page,
        width: width.into(),
        height: height.into(),
        storage: read(4).into(),
        regular_fonts: read_fonts(&read(5)),
        bold_fonts: read_fonts(&read(6)),
    };
    let data_folder = read(7);
    let Ok(app) = AndroidApp::new(&mut env, &app) else { return 0 };
    match game::start(app, movie, Path::new(&data_folder)) {
        Ok(host) => Box::into_raw(Box::new(host)) as jlong,
        Err(_) => 0,
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_destroy(_env: JNIEnv, _class: JClass, handle: jlong) {
    // SAFETY: See `host`.
    let host = unsafe { Box::from_raw(handle as *mut Arc<Host>) };
    host.send(Message::Quit);
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_setSurface(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    surface: JObject,
) {
    let window = if surface.is_null() {
        None
    } else {
        // SAFETY: Both are valid, as they come from the app.
        unsafe { NativeWindow::from_surface(env.get_raw(), surface.as_raw()) }
    };
    host(handle).set_window(window.map(Window));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onResized(_env: JNIEnv, _class: JClass, handle: jlong) {
    host(handle).send(Message::Resized);
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_setSides(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    width: jint,
) {
    host(handle).send(Message::Sides(width.into()));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_setScale(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    scale: jdouble,
) {
    host(handle).send(Message::Scale(scale));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_setFooter(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    width: jfloat,
    height: jfloat,
) {
    host(handle).send(Message::Footer(width.into(), height.into()));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_setInBackground(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    in_background: jboolean,
) {
    host(handle).send(Message::Background(in_background != 0));
}

/// Whether a flow runs, which needs the game to go on as usual even in the background.
#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_setWorking(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    working: jboolean,
) {
    host(handle).send(Message::Working(working != 0));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onLowMemory(_env: JNIEnv, _class: JClass, handle: jlong) {
    host(handle).send(Message::LowMemory);
}

/// Whether to describe with `onDetails` how well the game runs.
#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_setDetailed(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    detailed: jboolean,
) {
    host(handle).send(Message::Details(detailed != 0));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_setSmooth(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    smooth: jboolean,
) {
    host(handle).send(Message::Smooth(smooth != 0));
}

/// The numbers for `action` are those in `MouseAction` in `Game.kt`. Positions are in pixels of the surface.
#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onMouse(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    action: jint,
    x: jfloat,
    y: jfloat,
) {
    let (x, y) = (f64::from(x), f64::from(y));
    let button = MouseButton::Left;
    let event = match action {
        0 => PlayerEvent::MouseMove { x, y },
        1 => PlayerEvent::MouseDown { x, y, button, index: None },
        2 => PlayerEvent::MouseUp { x, y, button },
        3 => PlayerEvent::MouseLeave,
        _ => PlayerEvent::MouseWheel { delta: MouseWheelDelta::Lines(y) },
    };
    host(handle).send(Message::Event(event));
}

/// There's a line for each kind of scene.
#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_setZoomable(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    scenes: JString,
    menus: JString,
) {
    let scenes = string(&mut env, &scenes).lines().map(Into::into).collect();
    host(handle).send(Message::Zoomable(scenes, string(&mut env, &menus)));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_setZoomPaused(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    paused: jboolean,
) {
    host(handle).send(Message::ZoomPaused(paused != 0));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onPinch(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    x1: jfloat,
    y1: jfloat,
    x2: jfloat,
    y2: jfloat,
) {
    let fingers = [[x1, y1], [x2, y2]].map(|finger| finger.map(f64::from));
    host(handle).send(Message::Pinch(fingers));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onPinchEnd(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    x1: jfloat,
    y1: jfloat,
    x2: jfloat,
    y2: jfloat,
    is_first_up: jboolean,
) {
    let fingers = [[x1, y1], [x2, y2]].map(|finger| finger.map(f64::from));
    host(handle).send(Message::PinchEnd(fingers, is_first_up != 0));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onText(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    text: JString,
) {
    let text = string(&mut env, &text);
    host(handle).send(Message::Text(text));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onComposing(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    text: JString,
) {
    let text = string(&mut env, &text);
    host(handle).send(Message::Composing(text));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onComposingEnd(_env: JNIEnv, _class: JClass, handle: jlong) {
    host(handle).send(Message::ComposingEnd);
}

/// Keys that keyboards on the screen have besides those for text. The numbers are Android's key codes.
#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onKey(_env: JNIEnv, _class: JClass, handle: jlong, code: jint) {
    let (physical_key, named_key, control) = match code {
        21 => (PhysicalKey::ArrowLeft, NamedKey::ArrowLeft, TextControlCode::MoveLeft),
        22 => (PhysicalKey::ArrowRight, NamedKey::ArrowRight, TextControlCode::MoveRight),
        66 => (PhysicalKey::Enter, NamedKey::Enter, TextControlCode::Enter),
        67 => (PhysicalKey::Backspace, NamedKey::Backspace, TextControlCode::Backspace),
        112 => (PhysicalKey::Delete, NamedKey::Delete, TextControlCode::Delete),
        _ => return,
    };
    let key = KeyDescriptor {
        physical_key,
        logical_key: LogicalKey::Named(named_key),
        key_location: KeyLocation::Standard,
    };
    for event in [PlayerEvent::KeyDown { key }, PlayerEvent::TextControl { code: control }, PlayerEvent::KeyUp { key }] {
        host(handle).send(Message::Event(event));
    }
}

/// `args` is an array in JSON.
#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_call(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    name: JString,
    args: JString,
) {
    let name = string(&mut env, &name);
    let args = serde_json::from_str(&string(&mut env, &args)).map(game::from_json);
    let args = if let Ok(Value::List(args)) = args { args } else { Vec::new() };
    host(handle).send(Message::Call(name, args));
}

fn ask(handle: jlong, id: jlong, question: Question) {
    host(handle).ask(id, question);
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_inspect(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    x: jfloat,
    y: jfloat,
) {
    ask(handle, id, Question::At(x.into(), y.into()));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_record(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    x: jfloat,
    y: jfloat,
) {
    ask(handle, id, Question::Record(x.into(), y.into()));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_tap(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    x: jint,
    y: jint,
    width: jint,
    height: jint,
) {
    ask(handle, id, Question::Tap { x: x as u32, y: y as u32, width: width as u32, height: height as u32 });
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_press(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    selector: JString,
) {
    ask(handle, id, Question::Press(string(&mut env, &selector)));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_fill(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    selector: JString,
    text: JString,
) {
    let selector = string(&mut env, &selector);
    ask(handle, id, Question::Fill(selector, string(&mut env, &text)));
}

/// There's a text on each line.
#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_hurry(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    texts: JString,
) {
    let texts = string(&mut env, &texts);
    ask(handle, id, Question::Hurry(texts.lines().map(String::from).collect()));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_cancelClicks(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    through: jlong,
) {
    host(handle).cancel_clicks(through);
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_selectorError(
    mut env: JNIEnv,
    _class: JClass,
    selector: JString,
) -> jni::sys::jstring {
    let selector = string(&mut env, &selector);
    match game::selector_error(&selector) {
        None => std::ptr::null_mut(),
        Some(rest) => env.new_string(rest).map(JString::into_raw).unwrap_or_default(),
    }
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_find(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    selector: JString,
    keys: JString,
) {
    let selector = string(&mut env, &selector);
    ask(handle, id, Question::Find(selector, string(&mut env, &keys)));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_outline(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    selector: JString,
    depth: jint,
) {
    ask(handle, id, Question::Outline(string(&mut env, &selector), depth as u32));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_click(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    selector: JString,
) {
    ask(handle, id, Question::Click(string(&mut env, &selector)));
}

/// See `Stats::values`.
#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_getStats(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jlongArray {
    let values = host(handle).stats.values();
    let array: jni::errors::Result<JLongArray> = env.new_long_array(values.len() as i32);
    array.map_or(std::ptr::null_mut(), |array| {
        let _ = env.set_long_array_region(&array, 0, &values);
        array.into_raw()
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onResponse(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    status: jint,
    url: JString,
    content_type: JString,
    length: jlong,
    redirected: jboolean,
) {
    let event = Fetched::Response {
        status: status as u16,
        url: string(&mut env, &url),
        content_type: read_string(&mut env, content_type.into()).ok().flatten(),
        length: u64::try_from(length).ok(),
        redirected: redirected != 0,
    };
    host(handle).on_fetched(id, event);
}

/// Returns whether the game still wants the rest.
#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onData(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    data: JByteArray,
    length: jint,
) -> jboolean {
    let mut bytes = vec![0; length as usize];
    if env.get_byte_array_region(&data, 0, &mut bytes).is_err() {
        return 0;
    }
    let bytes = bytes.into_iter().map(|byte| byte as u8).collect();
    host(handle).on_fetched(id, Fetched::Data(bytes)).into()
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_redwar_flashbrowser_GamePlayer_onFetchEnd(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    id: jlong,
    error: JString,
) {
    if let Ok(Some(error)) = read_string(&mut env, error.into()) {
        host(handle).on_fetched(id, Fetched::Failed(error));
    }
    host(handle).end_fetch(id);
}
