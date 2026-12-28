//! Talks with the main program, by way of the standard input and output.
//!
//! Each message has its length and its kind in front of it. Most of them are JSON, and the others are parts of downloads, which have the
//! number of that at the beginning.

use serde_json::Value;
use std::io::{self, Read, Write};

const MESSAGE: u8 = 0;
const DATA: u8 = 1;

pub enum Input {
    Message(Value),
    Data(i64, Vec<u8>),
}

/// Waits for what the main program has to say next. Returns nothing once it has ended.
pub fn read() -> Option<Input> {
    let mut input = io::stdin().lock();
    let mut head = [0; 5];
    input.read_exact(&mut head).ok()?;
    let [length @ .., kind] = head;
    let mut content = vec![0; u32::from_le_bytes(length) as usize];
    input.read_exact(&mut content).ok()?;
    if kind == DATA {
        let (id, _) = content.split_first_chunk()?;
        let id = i64::from_le_bytes(*id);
        content.drain(..8);
        return Some(Input::Data(id, content));
    }
    serde_json::from_slice(&content).ok().map(Input::Message)
}

/// Can be called from any thread. If the main program isn't there any more, this one ends soon as well.
pub fn send(message: Value) {
    let content = message.to_string();
    let mut output = io::stdout().lock();
    let head = [&(content.len() as u32).to_le_bytes()[..], &[MESSAGE]].concat();
    let _ = output.write_all(&head).and_then(|()| output.write_all(content.as_bytes())).and_then(|()| output.flush());
}
