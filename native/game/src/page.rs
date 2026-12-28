//! Lets the game call functions of the page that it belongs to, which is still open in a browser.

use crate::host::Host;
use ruffle_core::context::UpdateContext;
use ruffle_core::external::{ExternalInterfaceProvider, Value};
use serde_json::{Map, Number, Value as Json};
use std::sync::Arc;

pub struct Page {
    pub host: Arc<Host>,

    /// The name of the game's element within the page.
    pub id: String,
}

impl ExternalInterfaceProvider for Page {
    fn call_method(&self, _context: &mut UpdateContext<'_>, name: &str, args: &[Value]) -> Value {
        let args = Json::Array(args.iter().map(to_json).collect());
        match self.host.app.call_page(name, &args.to_string()) {
            Some(result) => serde_json::from_str(&result).map_or(Value::Undefined, from_json),
            None => Value::Undefined,
        }
    }

    fn on_callback_available(&self, name: &str) {
        self.host.app.on_callback_available(name);
    }

    fn get_id(&self) -> Option<String> {
        Some(self.id.clone())
    }
}

fn to_json(value: &Value) -> Json {
    match value {
        Value::Undefined | Value::Null => Json::Null,
        Value::Bool(value) => Json::Bool(*value),
        Value::Number(value) if value.fract() == 0.0 && value.abs() < 9e15 => Json::Number((*value as i64).into()),
        Value::Number(value) => Number::from_f64(*value).map_or(Json::Null, Json::Number),
        Value::String(value) => Json::String(value.clone()),
        Value::Object(value) => Json::Object(value.iter().map(|(name, value)| (name.clone(), to_json(value))).collect::<Map<_, _>>()),
        Value::List(value) => Json::Array(value.iter().map(to_json).collect()),
    }
}

pub fn from_json(value: Json) -> Value {
    match value {
        Json::Null => Value::Null,
        Json::Bool(value) => Value::Bool(value),
        Json::Number(value) => Value::Number(value.as_f64().unwrap_or(f64::NAN)),
        Json::String(value) => Value::String(value),
        Json::Array(value) => Value::List(value.into_iter().map(from_json).collect()),
        Json::Object(value) => Value::Object(value.into_iter().map(|(name, value)| (name, from_json(value))).collect()),
    }
}
