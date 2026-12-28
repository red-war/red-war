//! What the player needs from the system: fonts, the keyboard, the clipboard and the mouse pointer.

use crate::host::Host;
use memmap2::Mmap;
use ruffle_core::backend::ui::{
    DialogResultFuture, FileFilter, FontDefinition, FullscreenError, LanguageIdentifier, MouseCursor,
    MultiDialogResultFuture, UiBackend,
};
use ruffle_core::font::{FontFileData, FontQuery};
use ruffle_core::ttf_parser::Face;
use std::fs::File;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use url::Url;

/// A font of the system that has Chinese characters.
pub struct SystemFont {
    data: Arc<dyn AsRef<[u8]>>,
    index: u32,
}

impl SystemFont {
    fn open(path: &Path, index: u32) -> std::io::Result<Self> {
        let file = File::open(path)?;
        // SAFETY: Nobody changes the files of the system's fonts.
        let data = unsafe { Mmap::map(&file) }?;
        Ok(Self { data: Arc::new(data), index })
    }

    /// Whether it has the characters that nearly every text needs. Phones can have others registered for Chinese, for example some that only
    /// have Latin letters and digits, and nothing would be seen of the rest.
    fn is_suitable(&self) -> bool {
        const USUAL: &str = "的一是不了在有人大国中战Aa0";
        let Ok(face) = Face::parse((*self.data).as_ref(), self.index) else { return false };
        USUAL.chars().all(|c| face.glyph_index(c).is_some_and(|glyph| face.glyph_bounding_box(glyph).is_some()))
    }

    /// Opens the first suitable one of these, given by their paths and the index within the file. Also returns its path.
    pub fn find(candidates: &[(PathBuf, u32)]) -> Option<(Self, &Path)> {
        candidates.iter().find_map(|(path, index)| {
            let font = Self::open(path, *index).inspect_err(|e| log::warn!("No font {}: {e}", path.display())).ok()?;
            font.is_suitable().then_some((font, path.as_path()))
        })
    }
}

pub struct Ui {
    pub host: Arc<Host>,
    pub regular: Option<SystemFont>,
    pub bold: Option<SystemFont>,
    pub mouse_visible: bool,
}

impl UiBackend for Ui {
    fn mouse_visible(&self) -> bool {
        self.mouse_visible
    }

    fn set_mouse_visible(&mut self, visible: bool) {
        self.mouse_visible = visible;
    }

    fn set_mouse_cursor(&mut self, cursor: MouseCursor) {
        self.host.app.set_cursor(cursor);
    }

    fn clipboard_content(&mut self) -> String {
        self.host.app.clipboard().unwrap_or_default()
    }

    fn set_clipboard_content(&mut self, content: String) {
        self.host.app.set_clipboard(&content);
    }

    /// Only the program decides about this. The game would leave the mode when it opens certain windows, because Flash Player
    /// didn't allow typing in it.
    fn set_fullscreen(&mut self, is_full: bool) -> Result<(), FullscreenError> {
        if is_full { Ok(()) } else { Err("It doesn't adapt to the screen without this.".into()) }
    }

    fn display_root_movie_download_failed_message(&self, _invalid_swf: bool, error: String) {
        self.host.app.note(&format!("can't load the game: {error}"));
    }

    fn message(&self, message: &str) {
        self.host.app.note(message);
    }

    fn open_virtual_keyboard(&self) {
        self.host.app.set_typing(true);
    }

    fn close_virtual_keyboard(&self) {
        self.host.app.set_typing(false);
    }

    fn language(&self) -> LanguageIdentifier {
        "zh-CN".parse().expect("valid language")
    }

    fn display_unsupported_video(&self, _url: Url) {}

    /// Has all text in the same font, since phones don't have those that the game asks for, and what it looks like is the same everywhere.
    fn load_device_font(&self, query: &FontQuery, register: &mut dyn FnMut(FontDefinition)) {
        let bold = self.bold.as_ref().filter(|_| query.is_bold);
        if let Some(font) = bold.or(self.regular.as_ref()) {
            register(FontDefinition::FontFile {
                name: query.name.clone(),
                is_bold: query.is_bold,
                is_italic: query.is_italic,
                data: FontFileData::new_shared(font.data.clone()),
                index: font.index,
            });
        }
    }

    fn sort_device_fonts(&self, _query: &FontQuery, _register: &mut dyn FnMut(FontDefinition)) -> Vec<FontQuery> {
        Vec::new()
    }

    fn display_file_open_dialog(&mut self, _filters: Vec<FileFilter>) -> Option<DialogResultFuture> {
        None
    }

    fn display_file_open_dialog_multiple(&mut self, _filters: Vec<FileFilter>) -> Option<MultiDialogResultFuture> {
        None
    }

    fn display_file_save_dialog(&mut self, _file_name: String, _title: String) -> Option<DialogResultFuture> {
        None
    }

    fn close_file_dialog(&mut self) {}
}

#[cfg(all(test, windows))]
mod tests {
    use super::*;

    #[test]
    fn fonts_without_chinese_characters_are_left_out() {
        let fonts = Path::new(r"C:\Windows\Fonts");
        let find = |names: &[&str]| {
            let candidates: Vec<_> = names.iter().map(|name| (fonts.join(name), 0)).collect();
            SystemFont::find(&candidates).map(|(_, path)| path.file_name().unwrap().to_string_lossy().into_owned())
        };
        assert_eq!(find(&["missing.ttf", "arial.ttf", "simsun.ttc", "msyh.ttc"]).as_deref(), Some("simsun.ttc"));
        assert_eq!(find(&["arial.ttf"]), None);
    }
}
