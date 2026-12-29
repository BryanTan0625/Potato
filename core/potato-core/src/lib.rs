//! Potato film engine (`potato-core`).
//!
//! Exposes the film catalog, two-stage physically based film LUTs for the OpenGL preview,
//! exposure math, Ultra HDR / JPEG negative decoding, interactive `EditSession`, and zero-copy
//! 50-200MP rendering via UniFFI.

uniffi::setup_scaffolding!();

pub mod color;
pub mod date_stamp;
pub mod emulsion;
pub mod exposure;
pub mod film;
pub mod flash;
pub mod lens_filter;
pub mod negative;
pub mod pipeline;

pub use film::{FilmInfo, PreviewLut};
pub use pipeline::{EditSession, PreviewFrame, RenderOutput, RenderRequest};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum PotatoError {
    #[error("Unknown film id: {0}")]
    InvalidFilm(String),
    #[error("I/O error: {0}")]
    Io(String),
    #[error("Decode error: {0}")]
    Decode(String),
    #[error("Encode error: {0}")]
    Encode(String),
}

#[uniffi::export]
pub fn core_version() -> String {
    env!("CARGO_PKG_VERSION").to_string()
}

#[uniffi::export]
pub fn ev_to_ae_index(ev: f32, step: f32, min_index: i32, max_index: i32) -> i32 {
    exposure::ev_to_ae_index(ev, step, min_index, max_index)
}

#[uniffi::export]
pub fn snap_ev(ev: f32, step: f32) -> f32 {
    exposure::snap_ev(ev, step)
}

#[uniffi::export]
pub fn snap_wb(wb: f32, step: f32) -> f32 {
    exposure::snap_wb(wb, step)
}

#[uniffi::export]
pub fn list_films() -> Vec<FilmInfo> {
    film::list_films()
}

#[uniffi::export]
pub fn film_preview_lut(film_id: String) -> Result<PreviewLut, PotatoError> {
    film::get_preview_lut(&film_id).ok_or(PotatoError::InvalidFilm(film_id))
}

#[uniffi::export]
pub fn render(req: RenderRequest) -> Result<RenderOutput, PotatoError> {
    pipeline::render_file(&req)
}

#[cfg(test)]
mod tests;
