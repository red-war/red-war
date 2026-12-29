//! Remembers what the player logs in with, if they want that. The page for it asks for what's known, and tells what they have typed, see
//! `password.js`. The main program keeps it, but only in a form that Windows has encrypted for the user of this computer, so it's of no use
//! to anybody who gets hold of the file.

use crate::link;
use serde_json::{Value, json};
use std::cell::RefCell;
use std::rc::Rc;
use webview2_com::Microsoft::Web::WebView2::Win32::{
    ICoreWebView2, ICoreWebView2_4, ICoreWebView2Frame, ICoreWebView2Frame2, ICoreWebView2WebMessageReceivedEventArgs,
};
use webview2_com::{FrameCreatedEventHandler, FrameWebMessageReceivedEventHandler, take_pwstr};
use windows::Win32::Foundation::{HLOCAL, LocalFree};
use windows::Win32::Security::Cryptography::{CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData, CryptUnprotectData};
use windows::core::{HSTRING, Interface, PWSTR, Result, w};

/// Has to run in all frames before anything of their own. It only does something in the one that is at this address.
pub const SCRIPT: &str = include_str!("password.js");
const PAGE: &str = "https://xui.ptlogin2.qq.com/";

/// What there is to know about it at the moment. Both logins have a `user` and a `password`, or they are null.
struct State {
    is_on: bool,

    /// What the player has logged in with the last time.
    known: Value,

    /// What they have just tried to log in with.
    typed: Value,
}

#[derive(Clone)]
pub struct Passwords(Rc<RefCell<State>>);

impl Passwords {
    /// The secret is what [`Self::secret`] has returned the last time, or empty.
    pub fn new(is_on: bool, secret: &str) -> Self {
        // It can't be read any more if the player has moved to another computer. Then they only have to type it again.
        let known = decrypt(secret).and_then(|text| serde_json::from_slice(&text).ok()).unwrap_or_default();
        Self(Rc::new(RefCell::new(State { is_on, known, typed: Value::Null })))
    }

    /// Has the frames of a page talk to this.
    pub fn watch(&self, view: &ICoreWebView2) -> Result<()> {
        let passwords = self.clone();
        let handler = FrameCreatedEventHandler::create(Box::new(move |_, args| {
            let Some(args) = args else { return Ok(()) };
            let passwords = passwords.clone();
            let handler = FrameWebMessageReceivedEventHandler::create(Box::new(move |frame, args| match (frame, args) {
                (Some(frame), Some(args)) => passwords.on_message(&frame, &args),
                _ => Ok(()),
            }));
            // SAFETY: The handler is there for as long as the frame.
            unsafe { args.Frame()?.cast::<ICoreWebView2Frame2>()?.add_WebMessageReceived(&handler, &mut 0) }
        }));
        // SAFETY: The handler is there for as long as the page.
        unsafe { view.cast::<ICoreWebView2_4>()?.add_FrameCreated(&handler, &mut 0) }
    }

    fn on_message(&self, frame: &ICoreWebView2Frame, args: &ICoreWebView2WebMessageReceivedEventArgs) -> Result<()> {
        let (mut source, mut message) = (PWSTR::null(), PWSTR::null());
        // SAFETY: The texts are given back by `take_pwstr`.
        unsafe {
            args.Source(&mut source)?;
            args.WebMessageAsJson(&mut message)?;
        }
        let (source, message) = (take_pwstr(source), take_pwstr(message));
        // There are others in the page, such as for ads
        let Some(mut message) = serde_json::from_str::<Value>(&message).ok().filter(|_| source.starts_with(PAGE)) else { return Ok(()) };
        let mut state = self.0.borrow_mut();
        match message["type"].as_str() {
            Some("ready") => {
                let answer = json!({ "on": state.is_on, "login": state.known }).to_string();
                // SAFETY: The browser makes a copy of the text.
                unsafe { frame.cast::<ICoreWebView2Frame2>()?.PostWebMessageAsJson(&HSTRING::from(answer))? };
            }
            Some("typed") => state.typed = message["login"].take(),
            Some("remember") => {
                state.is_on = message["on"] == true;
                if !state.is_on {
                    (state.known, state.typed) = (Value::Null, Value::Null);
                }
                link::send(json!({ "type": "remember", "on": state.is_on }));
            }
            _ => {}
        }
        Ok(())
    }

    /// What the player has logged in with just now, for the main program to keep. There's nothing if they don't want that, or if they didn't
    /// need a password.
    pub fn secret(&self) -> Option<String> {
        let state = self.0.borrow();
        let text = state.typed.is_object().then(|| state.typed.to_string())?;
        encrypt(text.as_bytes()).inspect_err(|e| log::warn!("The password can't be saved: {e}")).ok()
    }
}

/// Has Windows encrypt something in a way that only the same user of this computer can undo, see [`decrypt`].
fn encrypt(data: &[u8]) -> Result<String> {
    let (input, mut output) = (blob(data), CRYPT_INTEGER_BLOB::default());
    // SAFETY: The input is only read, and `take` gives back the output.
    let secret = unsafe {
        CryptProtectData(&input, w!("QQ"), None, None, None, CRYPTPROTECT_UI_FORBIDDEN, &mut output)?;
        take(output)
    };
    Ok(secret.iter().map(|byte| format!("{byte:02x}")).collect())
}

fn decrypt(secret: &str) -> Option<Vec<u8>> {
    let pairs = secret.as_bytes().chunks(2).map(|pair| u8::from_str_radix(std::str::from_utf8(pair).ok()?, 16).ok());
    let data = pairs.collect::<Option<Vec<_>>>().filter(|data| !data.is_empty())?;
    let (input, mut output) = (blob(&data), CRYPT_INTEGER_BLOB::default());
    // SAFETY: The same as above.
    unsafe {
        CryptUnprotectData(&input, None, None, None, None, CRYPTPROTECT_UI_FORBIDDEN, &mut output).ok()?;
        Some(take(output))
    }
}

fn blob(data: &[u8]) -> CRYPT_INTEGER_BLOB {
    CRYPT_INTEGER_BLOB { cbData: data.len() as u32, pbData: data.as_ptr().cast_mut() }
}

/// # Safety
/// This has to be what one of the functions of Windows above has returned.
unsafe fn take(output: CRYPT_INTEGER_BLOB) -> Vec<u8> {
    // SAFETY: It's as long as it says, and nobody else needs it.
    unsafe {
        let data = std::slice::from_raw_parts(output.pbData, output.cbData as usize).to_vec();
        LocalFree(Some(HLOCAL(output.pbData.cast())));
        data
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_windows_can_read_what_was_encrypted() {
        let text = "{\"user\":\"10010001\",\"password\":\"geheim 密码\"}".as_bytes();
        let secret = encrypt(text).unwrap();
        assert_eq!(decrypt(&secret).unwrap(), text);
        let bytes: Vec<u8> = (0..secret.len()).step_by(2).map(|i| u8::from_str_radix(&secret[i..i + 2], 16).unwrap()).collect();
        assert!(!bytes.windows(6).any(|part| part == b"geheim"));
    }

    #[test]
    fn a_secret_that_cannot_be_read_is_like_none() {
        let secret = encrypt(b"x").unwrap();
        let changed = secret.replace(&secret[secret.len() - 4..], "0000");
        for broken in ["", "0", "zz", "00ff", "密码", changed.as_str()] {
            assert_eq!(decrypt(broken), None, "{broken}");
            assert!(Passwords::new(true, broken).0.borrow().known.is_null());
        }
    }

    #[test]
    fn nothing_is_kept_without_a_password() {
        let passwords = Passwords::new(true, "");
        assert_eq!(passwords.secret(), None);
        passwords.0.borrow_mut().typed = json!({ "user": "1", "password": "2" });
        let secret = passwords.secret().unwrap();
        assert_eq!(Passwords::new(true, &secret).0.borrow().known, json!({ "user": "1", "password": "2" }));
    }
}
