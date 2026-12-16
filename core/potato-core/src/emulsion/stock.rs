//! Serde schema for physical film-stock and finish (scan / print / projection) descriptions,
//! plus the characteristic (H&D) curve model.

use serde::Deserialize;

/// Gaussian lobe list `[[peak_nm, sigma_nm, weight], ...]`.
pub type Lobes = Vec<[f32; 3]>;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StockKind {
    ColorNegative,
    Slide,
    BlackWhite,
}

impl StockKind {
    pub fn parse(kind: &str) -> Self {
        match kind {
            "slide" => StockKind::Slide,
            "bw" => StockKind::BlackWhite,
            _ => StockKind::ColorNegative, // color_negative, cine
        }
    }
}

/// Smooth characteristic curve, expressed as density vs. relative log10 exposure
/// (`x = 0` is an 18% grey card at box speed).
///
/// A straight line of slope `gamma` through `(0, d_mid)` is bounded by a soft-plus *toe*
/// (low-exposure end) and *shoulder* (high-exposure end), whose softness is given in density units.
/// `direction = +1` for negative-working media (density rises with exposure: negatives, paper),
/// `-1` for positive-working media (slides, display curves).
#[derive(Debug, Clone, Copy, Deserialize)]
pub struct Curve {
    pub gamma: f32,
    pub d_mid: f32,
    pub d_min: f32,
    pub d_max: f32,
    #[serde(default = "default_toe")]
    pub toe: f32,
    #[serde(default = "default_shoulder")]
    pub shoulder: f32,
}

fn default_toe() -> f32 {
    0.22
}
fn default_shoulder() -> f32 {
    0.30
}

#[inline]
fn softplus(z: f32) -> f32 {
    if z > 20.0 {
        z
    } else if z < -20.0 {
        z.exp()
    } else {
        z.exp().ln_1p()
    }
}

impl Curve {
    #[inline]
    pub fn eval(&self, x: f32, direction: f32) -> f32 {
        let lin = self.d_mid + direction * self.gamma * x;
        // Softness at the d_min bound / d_max bound depends on which end of the exposure scale they sit.
        let (soft_lo, soft_hi) = if direction > 0.0 {
            (self.toe.max(1e-3), self.shoulder.max(1e-3))
        } else {
            (self.shoulder.max(1e-3), self.toe.max(1e-3))
        };
        let above_min = self.d_min + soft_lo * softplus((lin - self.d_min) / soft_lo);
        self.d_max - soft_hi * softplus((self.d_max - above_min) / soft_hi)
    }

    pub fn scaled(&self, contrast: f32) -> Self {
        Self { gamma: self.gamma * contrast, ..*self }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct LayerSet<T> {
    pub red: T,
    pub green: T,
    pub blue: T,
}

impl<T: Clone> LayerSet<T> {
    pub fn to_array(&self) -> [T; 3] {
        [self.red.clone(), self.green.clone(), self.blue.clone()]
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct Dye {
    /// Principal absorption band of the dye (unit peak density).
    pub main: Lobes,
    /// Unwanted ("impure") side absorptions, as density per unit dye amount.
    #[serde(default)]
    pub unwanted: Lobes,
}

#[derive(Debug, Clone, Deserialize)]
pub struct DyeSet {
    pub cyan: Dye,
    pub magenta: Dye,
    pub yellow: Dye,
    /// Coloured-coupler masking strength (0 = none, 1 = unwanted absorptions fully cancelled).
    #[serde(default)]
    pub mask: f32,
}

#[derive(Debug, Clone, Deserialize)]
pub struct Light {
    /// Colour temperature of the light the scene is assumed to be lit by (after the phone's AWB).
    #[serde(default = "default_cct")]
    pub scene_cct: f32,
    /// Colour temperature the emulsion is balanced for (5500 daylight, 3200 tungsten).
    #[serde(default = "default_cct")]
    pub balance_cct: f32,
}

fn default_cct() -> f32 {
    5500.0
}

impl Default for Light {
    fn default() -> Self {
        Self { scene_cct: 5500.0, balance_cct: 5500.0 }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct Interimage {
    /// DIR-coupler interimage matrix: row = inhibited layer, column = inhibiting layer, order R, G, B.
    pub matrix: [[f32; 3]; 3],
}

impl Default for Interimage {
    fn default() -> Self {
        Self { matrix: [[0.0; 3]; 3] }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct GrainSpec {
    #[serde(default)]
    pub amount: f32,
    #[serde(default = "one")]
    pub size: f32,
    /// Relative grain size per dye layer (R, G, B). Blue-sensitive (yellow) layers are coarsest.
    #[serde(default = "default_layer_size")]
    pub layer_size: [f32; 3],
    /// Fraction of grain variance shared between layers (0 = fully independent colour grain).
    #[serde(default = "default_chroma")]
    pub shared: f32,
}

fn one() -> f32 {
    1.0
}
fn default_layer_size() -> [f32; 3] {
    [1.0, 0.9, 1.2]
}
fn default_chroma() -> f32 {
    0.45
}

impl Default for GrainSpec {
    fn default() -> Self {
        Self { amount: 0.0, size: 1.0, layer_size: default_layer_size(), shared: default_chroma() }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct HalationSpec {
    #[serde(default)]
    pub amount: f32,
    #[serde(default = "default_hal_radius")]
    pub radius: f32,
    /// Threshold in stops above an 18% grey card where back-scattered light becomes significant.
    #[serde(default = "default_hal_threshold")]
    pub threshold_ev: f32,
    /// Spectral split of the reflected light reaching the R, G, B records.
    #[serde(default = "default_hal_tint")]
    pub tint: [f32; 3],
}

fn default_hal_radius() -> f32 {
    0.008
}
fn default_hal_threshold() -> f32 {
    2.3
}
fn default_hal_tint() -> [f32; 3] {
    [1.0, 0.22, 0.04]
}

impl Default for HalationSpec {
    fn default() -> Self {
        Self { amount: 0.0, radius: 0.008, threshold_ev: 2.3, tint: default_hal_tint() }
    }
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct VignetteSpec {
    #[serde(default)]
    pub amount: f32,
}

/// Lab-operator adjustments applied in the finish stage (never as an image overlay).
#[derive(Debug, Clone, Deserialize)]
pub struct FinishTrim {
    /// Print/scan exposure trim in stops.
    #[serde(default)]
    pub exposure: f32,
    /// Per-channel colour balance trim (R, G, B) in stops of printing light / scanner levels.
    #[serde(default)]
    pub balance: [f32; 3],
    #[serde(default = "one")]
    pub saturation: f32,
    #[serde(default = "one")]
    pub contrast: f32,
}

impl Default for FinishTrim {
    fn default() -> Self {
        Self { exposure: 0.0, balance: [0.0; 3], saturation: 1.0, contrast: 1.0 }
    }
}

/// Complete physical film stock description (one `films/*.toml` file).
#[derive(Debug, Clone, Deserialize)]
pub struct StockSpec {
    pub id: String,
    pub name: String,
    pub iso: u32,
    pub kind: String,
    #[serde(default = "default_accent")]
    pub accent_hex: String,
    #[serde(default)]
    pub description: String,
    /// Real-world reference emulsion (documentation only).
    #[serde(default)]
    pub reference: String,
    pub finish: String,
    #[serde(default)]
    pub light: Light,
    /// Spectral sensitivities: for colour stocks `red`/`green`/`blue`; for B&W `panchromatic`.
    #[serde(default)]
    pub sensitivity: Option<LayerSet<Lobes>>,
    #[serde(default)]
    pub panchromatic: Option<Lobes>,
    /// Colour stocks: per-layer curves; B&W: `neutral` curve.
    #[serde(default)]
    pub curves: Option<LayerSet<Curve>>,
    #[serde(default)]
    pub neutral_curve: Option<Curve>,
    #[serde(default)]
    pub interimage: Interimage,
    #[serde(default)]
    pub dyes: Option<DyeSet>,
    #[serde(default)]
    pub grain: GrainSpec,
    #[serde(default)]
    pub halation: HalationSpec,
    #[serde(default)]
    pub vignette: VignetteSpec,
    #[serde(default)]
    pub trim: FinishTrim,
}

fn default_accent() -> String {
    "#E8A33D".to_string()
}

/// Finish profile (one `films/finishes/*.toml` file).
#[derive(Debug, Clone, Deserialize)]
pub struct FinishSpec {
    pub id: String,
    /// `scan` (lab scanner), `print` (optical RA-4 print), `view` (slide on a light box / projector).
    pub mode: String,
    #[serde(default = "one")]
    pub saturation: f32,
    #[serde(default)]
    pub flare: f32,
    /// Scanner colour-correction matrix applied to linear output (identity if absent).
    #[serde(default)]
    pub matrix: Option<[[f32; 3]; 3]>,
    /// Scanner channel spectral responses (scan mode).
    #[serde(default)]
    pub scanner: Option<LayerSet<Lobes>>,
    /// Output tone curve (scan mode, positive-working) or paper curve (print mode, negative-working).
    #[serde(default)]
    pub curve: Option<Curve>,
    /// Print mode: paper sensitivities and paper dyes.
    #[serde(default)]
    pub paper_sensitivity: Option<LayerSet<Lobes>>,
    #[serde(default)]
    pub paper_dyes: Option<DyeSet>,
    #[serde(default = "default_enlarger")]
    pub enlarger_cct: f32,
    /// Viewing illuminant (print) or projector / light-box lamp (view).
    #[serde(default = "default_view")]
    pub viewing_cct: f32,
    /// Neutral print tone for B&W (multipliers on linear R, G, B).
    #[serde(default = "default_tone")]
    pub tone: [f32; 3],
}

fn default_enlarger() -> f32 {
    3200.0
}
fn default_view() -> f32 {
    5000.0
}
fn default_tone() -> [f32; 3] {
    [1.0, 1.0, 1.0]
}
