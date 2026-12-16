//! Physically based emulsion simulation (spectral sensitivities, H&D curves, DIR couplers,
//! dye spectra, coloured-coupler masking, and scan / print / projection finishes).

pub mod model;
pub mod spectral;
pub mod stock;

pub use model::{decode_log, encode_log, FilmModel, LOG_MAX, LOG_MIN, MID_GREY};
pub use stock::{FinishSpec, StockKind, StockSpec};
