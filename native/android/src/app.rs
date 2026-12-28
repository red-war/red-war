//! Calls from the game to the app, which has them in `GamePlayer.kt`.

use game::App;
use game::ruffle_core::backend::navigator::{NavigationMethod, Request};
use game::ruffle_core::backend::ui::MouseCursor;
use jni::objects::{GlobalRef, JObject, JString, JValue};
use jni::{JNIEnv, JavaVM};

/// These are constants of Android's `PointerIcon`.
const TYPE_ARROW: i32 = 1000;
const TYPE_HAND: i32 = 1002;
const TYPE_TEXT: i32 = 1008;
const TYPE_GRAB: i32 = 1020;

pub struct AndroidApp {
    vm: JavaVM,
    object: GlobalRef,
}

impl AndroidApp {
    pub fn new(env: &mut JNIEnv, object: &JObject) -> jni::errors::Result<Self> {
        Ok(Self { vm: env.get_java_vm()?, object: env.new_global_ref(object)? })
    }

    /// The app's methods aren't supposed to throw. If one does, this goes on without its result.
    fn call<T>(&self, name: &str, action: impl FnOnce(&mut JNIEnv, &JObject) -> jni::errors::Result<T>) -> Option<T> {
        let mut env = match self.vm.attach_current_thread() {
            Ok(env) => env,
            Err(e) => {
                log::error!("Can't call {name}: {e}");
                return None;
            }
        };
        let result = env.with_local_frame(16, |env| action(env, self.object.as_obj()));
        if env.exception_check().unwrap_or_default() {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
        }
        result.inspect_err(|e| log::error!("{name} failed: {e}")).ok()
    }

    fn call_with_text(&self, name: &str, text: Option<&str>) {
        self.call(name, |env, app| {
            let text = nullable(env, text)?;
            env.call_method(app, name, "(Ljava/lang/String;)V", &[(&text).into()])?;
            Ok(())
        });
    }

    fn call_with_flag(&self, name: &str, flag: bool) {
        self.call(name, |env, app| {
            env.call_method(app, name, "(Z)V", &[flag.into()])?;
            Ok(())
        });
    }
}

impl App for AndroidApp {
    /// Threads that stay attached don't have to be made known to the app anew for each call.
    fn on_start(&self) {
        if let Err(e) = self.vm.attach_current_thread_permanently() {
            log::error!("Can't make the game's thread known: {e}");
        }
        // It has got a name without any meaning by that
        // SAFETY: This only copies the name.
        unsafe { libc::prctl(libc::PR_SET_NAME, c"game".as_ptr()) };
    }

    fn on_ended(&self, error: Option<&str>) {
        self.call_with_text("onEnded", error);
    }

    fn note(&self, event: &str) {
        self.call_with_text("note", Some(event));
    }

    fn on_details(&self, text: &str) {
        self.call_with_text("onDetails", Some(text));
    }

    fn on_connection_change(&self, connected: bool) {
        self.call_with_flag("onConnectionChange", connected);
    }

    fn on_answer(&self, id: i64, answer: Option<&str>) {
        self.call("onAnswer", |env, app| {
            let answer = nullable(env, answer)?;
            env.call_method(app, "onAnswer", "(JLjava/lang/String;)V", &[id.into(), (&answer).into()])?;
            Ok(())
        });
    }

    fn set_typing(&self, is_typing: bool) {
        self.call_with_flag("setKeyboardVisible", is_typing);
    }

    fn restart_typing(&self) {
        self.call("restartTyping", |env, app| {
            env.call_method(app, "restartTyping", "()V", &[])?;
            Ok(())
        });
    }

    fn set_cursor(&self, cursor: MouseCursor) {
        let kind = match cursor {
            MouseCursor::Arrow => TYPE_ARROW,
            MouseCursor::Hand => TYPE_HAND,
            MouseCursor::IBeam => TYPE_TEXT,
            MouseCursor::Grab => TYPE_GRAB,
        };
        self.call("setCursor", |env, app| {
            env.call_method(app, "setCursor", "(I)V", &[kind.into()])?;
            Ok(())
        });
    }

    fn set_clipboard(&self, text: &str) {
        self.call_with_text("setClipboard", Some(text));
    }

    fn clipboard(&self) -> Option<String> {
        self.call("getClipboard", |env, app| {
            let text = env.call_method(app, "getClipboard", "()Ljava/lang/String;", &[])?.l()?;
            read_string(env, text)
        })?
    }

    fn call_page(&self, function: &str, args: &str) -> Option<String> {
        self.call("callPage", |env, app| {
            let function = env.new_string(function)?;
            let args = env.new_string(args)?;
            let signature = "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;";
            let result = env.call_method(app, "callPage", signature, &[(&function).into(), (&args).into()])?.l()?;
            read_string(env, result)
        })?
    }

    fn on_callback_available(&self, name: &str) {
        self.call_with_text("onCallbackAvailable", Some(name));
    }

    fn navigate(&self, url: &str, target: &str, body: Option<&str>) {
        self.call("navigate", |env, app| {
            let url = env.new_string(url)?;
            let target = env.new_string(target)?;
            let body = nullable(env, body)?;
            let signature = "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V";
            env.call_method(app, "navigate", signature, &[(&url).into(), (&target).into(), (&body).into()])?;
            Ok(())
        });
    }

    fn fetch(&self, id: i64, url: &str, request: &Request) -> bool {
        let method = match request.method() {
            NavigationMethod::Get => "GET",
            NavigationMethod::Post => "POST",
        };
        let started = self.call("fetch", |env, app| {
            let url = env.new_string(url)?;
            let method = env.new_string(method)?;
            let headers = env.new_object_array(request.headers().len() as i32 * 2, "java/lang/String", JObject::null())?;
            for (i, text) in request.headers().iter().flat_map(|(name, value)| [name, value]).enumerate() {
                let text = env.new_string(text)?;
                env.set_object_array_element(&headers, i as i32, &text)?;
                env.delete_local_ref(text)?;
            }
            let (body, content_type) = match request.body() {
                Some((body, content_type)) => (env.byte_array_from_slice(body)?.into(), env.new_string(content_type)?.into()),
                None => (JObject::null(), JObject::null()),
            };
            let signature = "(JLjava/lang/String;Ljava/lang/String;[Ljava/lang/String;[BLjava/lang/String;)V";
            let args: [JValue; 6] =
                [id.into(), (&url).into(), (&method).into(), (&headers).into(), (&body).into(), (&content_type).into()];
            env.call_method(app, "fetch", signature, &args)?;
            Ok(())
        });
        started.is_some()
    }
}

fn nullable<'a>(env: &mut JNIEnv<'a>, text: Option<&str>) -> jni::errors::Result<JObject<'a>> {
    Ok(match text {
        Some(text) => env.new_string(text)?.into(),
        None => JObject::null(),
    })
}

pub fn read_string(env: &mut JNIEnv, object: JObject) -> jni::errors::Result<Option<String>> {
    if object.is_null() {
        return Ok(None);
    }
    Ok(Some(env.get_string(&JString::from(object))?.into()))
}
