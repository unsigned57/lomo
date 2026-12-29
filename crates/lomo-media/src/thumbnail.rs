use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom};

use exif::{DateTime, Error as ExifError, In, Reader, Tag, Value};
use fast_image_resize::{FilterType, ResizeAlg, ResizeOptions, Resizer};
use image::{
    DynamicImage, GrayImage, ImageDecoder, ImageEncoder, ImageFormat, ImageReader, Limits,
    RgbImage, codecs::jpeg::JpegEncoder, codecs::webp::WebPEncoder, metadata::Orientation,
};
use jpeg_decoder::{CodingProcess, Decoder as JpegDecoder, PixelFormat};
use lomo_core::LomoError;

use crate::error::{storage, validation};

const HASH_SIZE: u32 = 32;
const JPEG_QUALITY: u8 = 82;
const MAX_IMAGE_BYTES: u64 = 128 * 1024 * 1024;
const MAX_DECODE_BYTES: u64 = 192 * 1024 * 1024;
const MAX_DIMENSION: u32 = 32_768;

/// Target thumbnail tier for single-tier derivation.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ImagePreviewTier {
    Grid,
    Preview,
}

impl ImagePreviewTier {
    #[must_use]
    pub const fn longest_edge(self) -> u16 {
        match self {
            Self::Grid => 320,
            Self::Preview => 1024,
        }
    }
}

/// A single display tier. Opaque images use JPEG and transparent images retain alpha in WebP.
#[derive(Debug)]
pub struct ImagePreview {
    pub metadata: ImageMetadata,
    pub bytes: Vec<u8>,
}

/// Content identity and display geometry derived from one original image.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ImageMetadata {
    pub content_blake3: String,
    pub size_bytes: u64,
    pub width: u32,
    pub height: u32,
    pub orientation: u8,
    pub thumbhash: Vec<u8>,
}

/// Average display color from the DC terms of a projected `ThumbHash`.
#[must_use]
pub fn thumbhash_placeholder_argb(hash: &[u8]) -> Option<u32> {
    // Alpha, if present, reads the sixth byte of the ThumbHash header.
    if hash.len() < 6 {
        return None;
    }
    let Ok((red, green, blue, alpha)) = thumbhash::thumb_hash_to_average_rgba(hash) else {
        return None;
    };
    #[expect(
        clippy::cast_possible_truncation,
        clippy::cast_sign_loss,
        reason = "ThumbHash components are finite and clamped to the unit interval"
    )]
    let channels = [alpha, red, green, blue].map(|channel| (channel * 255.0).round() as u8);
    Some(u32::from_be_bytes(channels))
}

/// Builds only the requested thumbnail tier from a seekable original.
///
/// # Errors
/// Rejects unsupported, oversized, and corrupt images and surfaces input or encoding failures.
pub fn derive_image_tier<R: Read + Seek>(
    source: R,
    tier: ImagePreviewTier,
) -> Result<ImagePreview, LomoError> {
    let PreparedImage {
        metadata,
        oriented,
        mut resizer,
    } = decode_and_prepare(source, tier.longest_edge())?;
    let hash = if oriented.width().max(oriented.height()) <= HASH_SIZE {
        oriented.to_rgba8()
    } else {
        let size = fitted_size(oriented.width(), oriented.height(), HASH_SIZE);
        resize(&mut resizer, &oriented, size)?.into_rgba8()
    };
    let thumbhash =
        thumbhash::rgba_to_thumb_hash(hash.width() as usize, hash.height() as usize, hash.as_raw());
    Ok(ImagePreview {
        metadata: ImageMetadata {
            thumbhash,
            ..metadata
        },
        bytes: encode_derivative(oriented)?,
    })
}

struct PreparedImage {
    metadata: ImageMetadata,
    oriented: DynamicImage,
    resizer: Resizer,
}

fn decode_and_prepare<R: Read + Seek>(
    mut source: R,
    target_edge: u16,
) -> Result<PreparedImage, LomoError> {
    let size_bytes = source
        .seek(SeekFrom::End(0))
        .map_err(|error| input_error(&error))?;
    if size_bytes == 0 || size_bytes > MAX_IMAGE_BYTES {
        return Err(validation(
            "image_preview_input_size",
            "original image exceeds the preview input budget or is empty",
        ));
    }
    source.rewind().map_err(|error| input_error(&error))?;
    let mut source = DigestedImageSource::new(source, size_bytes);
    let reader = ImageReader::new(BufReader::new(&mut source))
        .with_guessed_format()
        .map_err(|error| input_error(&error))?;
    let DecodedImage {
        width,
        height,
        transform,
        pixels,
    } = decode_image(reader, target_edge)?;
    // Reduced JPEG dimensions round up independently. Use the original aspect ratio
    // to size the tier, then rotate the finished pixels and their display geometry.
    let target = fitted_size(width, height, u32::from(target_edge));
    let orientation = transform.to_exif();
    let (width, height) = if orientation >= 5 {
        (height, width)
    } else {
        (width, height)
    };
    let mut resizer = Resizer::new();
    let mut oriented = if (pixels.width(), pixels.height()) == target {
        pixels
    } else {
        let reduced = resize(&mut resizer, &pixels, target)?;
        drop(pixels);
        reduced
    };
    let content_hash = source.finish().map_err(|error| input_error(&error))?;
    resizer.reset_internal_buffers();
    oriented.apply_orientation(transform);
    Ok(PreparedImage {
        metadata: ImageMetadata {
            content_blake3: content_hash.to_hex().to_string(),
            size_bytes,
            width,
            height,
            orientation,
            thumbhash: Vec::new(),
        },
        oriented,
        resizer,
    })
}

struct DecodedImage {
    width: u32,
    height: u32,
    transform: Orientation,
    pixels: DynamicImage,
}

fn decode_image<R: BufRead + Seek>(
    mut reader: ImageReader<R>,
    target_edge: u16,
) -> Result<DecodedImage, LomoError> {
    if reader.format() == Some(ImageFormat::Jpeg) {
        let mut input = reader.into_inner();
        if let Some(decoded) = decode_reduced_jpeg(&mut input, target_edge)? {
            return Ok(decoded);
        }
        input.rewind().map_err(|error| input_error(&error))?;
        reader = ImageReader::with_format(input, ImageFormat::Jpeg);
    }
    let mut limits = Limits::default();
    limits.max_image_width = Some(MAX_DIMENSION);
    limits.max_image_height = Some(MAX_DIMENSION);
    limits.max_alloc = Some(MAX_DECODE_BYTES);
    reader.limits(limits);
    let mut decoder = reader
        .into_decoder()
        .map_err(|error| decode_error(&error))?;
    if decoder.total_bytes() > MAX_DECODE_BYTES {
        return Err(validation(
            "image_preview_decode_size",
            "decoded original exceeds the preview budget",
        ));
    }
    let (width, height) = decoder.dimensions();
    let transform = decoder
        .orientation()
        .map_err(|error| decode_error(&error))?;
    let pixels = DynamicImage::from_decoder(decoder).map_err(|error| decode_error(&error))?;
    Ok(DecodedImage {
        width,
        height,
        transform,
        pixels,
    })
}

fn decode_reduced_jpeg(
    source: impl Read,
    target_edge: u16,
) -> Result<Option<DecodedImage>, LomoError> {
    let jpeg_error =
        |error: &jpeg_decoder::Error| validation("image_preview_decode", &error.to_string());
    let mut decoder = JpegDecoder::new(source);
    match decoder.read_info() {
        Ok(()) => {}
        Err(jpeg_decoder::Error::Unsupported(_)) => return Ok(None),
        Err(error) => return Err(jpeg_error(&error)),
    }
    let info = decoder
        .info()
        .ok_or_else(|| validation("image_preview_decode", "JPEG frame metadata is missing"))?;
    let width = u32::from(info.width);
    let height = u32::from(info.height);
    let longest = width.max(height);
    if longest > MAX_DIMENSION || width.min(height) == 0 {
        return Err(validation(
            "image_preview_decode_size",
            "JPEG dimensions exceed the preview budget",
        ));
    }
    if longest <= u32::from(target_edge)
        || info.coding_process != CodingProcess::DctSequential
        || !matches!(info.pixel_format, PixelFormat::RGB24 | PixelFormat::L8)
    {
        return Ok(None);
    }
    // jpeg-decoder stops when either axis reaches its requested size. A rounded
    // short edge can satisfy that check while the long edge is still too small.
    let (scaled_width, scaled_height) = decoder
        .scale(target_edge, target_edge)
        .map_err(|error| jpeg_error(&error))?;
    let budget = usize::try_from(MAX_DECODE_BYTES)
        .map_err(|error| validation("image_preview_decode_size", &error.to_string()))?;
    decoder.set_max_decoding_buffer_size(budget);
    let raw = decoder.decode().map_err(|error| jpeg_error(&error))?;
    let w = u32::from(scaled_width);
    let h = u32::from(scaled_height);
    let pixels = if info.pixel_format == PixelFormat::L8 {
        GrayImage::from_raw(w, h, raw).map(DynamicImage::ImageLuma8)
    } else {
        RgbImage::from_raw(w, h, raw).map(DynamicImage::ImageRgb8)
    }
    .ok_or_else(|| {
        validation(
            "image_preview_decode",
            "JPEG pixels disagree with the decoded dimensions",
        )
    })?;
    let transform = decoder
        .exif_data()
        .and_then(Orientation::from_exif_chunk)
        .unwrap_or(Orientation::NoTransforms);
    Ok(Some(DecodedImage {
        width,
        height,
        transform,
        pixels,
    }))
}

struct DigestedImageSource<R> {
    input: R,
    length: u64,
    position: u64,
    digested: u64,
    hasher: blake3::Hasher,
}

impl<R: Read + Seek> DigestedImageSource<R> {
    fn new(input: R, length: u64) -> Self {
        Self {
            input,
            length,
            position: 0,
            digested: 0,
            hasher: blake3::Hasher::new(),
        }
    }

    fn hash_until(&mut self, end: u64) -> io::Result<()> {
        if end <= self.digested {
            return Ok(());
        }
        self.input.seek(SeekFrom::Start(self.digested))?;
        let mut skipped = self.input.by_ref().take(end - self.digested);
        self.hasher.update_reader(&mut skipped)?;
        if skipped.limit() != 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "original image changed during decoding",
            ));
        }
        self.digested = end;
        Ok(())
    }

    fn finish(mut self) -> io::Result<blake3::Hash> {
        self.hash_until(self.length)?;
        Ok(self.hasher.finalize())
    }
}

impl<R: Read + Seek> Read for DigestedImageSource<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let available = self.length.saturating_sub(self.position);
        let limit = usize::try_from((buf.len() as u64).min(available)).map_err(io::Error::other)?;
        if limit == 0 {
            return Ok(0);
        }
        self.hash_until(self.position)?;
        let bounded = buf
            .get_mut(..limit)
            .ok_or_else(|| io::Error::other("invalid image read limit"))?;
        let read = self.input.read(bounded)?;
        let already_hashed =
            usize::try_from(self.digested.saturating_sub(self.position).min(read as u64))
                .map_err(io::Error::other)?;
        self.position += read as u64;
        if read > already_hashed {
            let new = bounded
                .get(already_hashed..read)
                .ok_or_else(|| io::Error::other("invalid image read length"))?;
            self.hasher.update(new);
            self.digested = self.position;
        }
        Ok(read)
    }
}

impl<R: Seek> Seek for DigestedImageSource<R> {
    fn seek(&mut self, target: SeekFrom) -> io::Result<u64> {
        self.position = self.input.seek(target)?;
        Ok(self.position)
    }
}

fn fitted_size(width: u32, height: u32, limit: u32) -> (u32, u32) {
    let longest = width.max(height);
    if longest <= limit {
        return (width, height);
    }
    (
        (width * limit / longest).max(1),
        (height * limit / longest).max(1),
    )
}

fn resize(
    resizer: &mut Resizer,
    image: &DynamicImage,
    (width, height): (u32, u32),
) -> Result<DynamicImage, LomoError> {
    let mut target = DynamicImage::new(width, height, image.color());
    let options =
        ResizeOptions::new().resize_alg(ResizeAlg::SuperSampling(FilterType::Bilinear, 2));
    resizer
        .resize(image, &mut target, &options)
        .map_err(|error| storage("image_preview_resize", &error.to_string()))?;
    Ok(target)
}

/// Returns the civil capture date embedded in an image, when supplied by its camera.
///
/// # Errors
/// Surfaces malformed EXIF records and source I/O failures.
pub fn image_capture_date(source: impl Read + Seek) -> Result<Option<(u16, u8, u8)>, LomoError> {
    let metadata = match Reader::new().read_from_container(&mut BufReader::new(source)) {
        Ok(metadata) => metadata,
        Err(ExifError::NotFound(_) | ExifError::InvalidFormat("Unknown image format")) => {
            return Ok(None);
        }
        Err(error) => return Err(validation("invalid_image_exif", &error.to_string())),
    };
    for tag in [Tag::DateTimeOriginal, Tag::DateTimeDigitized, Tag::DateTime] {
        let Some(field) = metadata.get_field(tag, In::PRIMARY) else {
            continue;
        };
        let Value::Ascii(values) = &field.value else {
            return Err(validation("invalid_image_exif", "EXIF date is not ASCII"));
        };
        let Some(value) = values.first() else {
            continue;
        };
        match DateTime::from_ascii(value) {
            Ok(date) => return Ok(Some((date.year, date.month, date.day))),
            Err(ExifError::BlankValue(_)) => {}
            Err(error) => return Err(validation("invalid_image_exif", &error.to_string())),
        }
    }
    Ok(None)
}

fn encode_derivative(image: DynamicImage) -> Result<Vec<u8>, LomoError> {
    let mut bytes = Vec::new();
    if has_transparency(&image) {
        let rgba = image.into_rgba8();
        WebPEncoder::new_lossless(&mut bytes)
            .write_image(
                rgba.as_raw(),
                rgba.width(),
                rgba.height(),
                image::ExtendedColorType::Rgba8,
            )
            .map_err(|error| storage("image_preview_encode", &error.to_string()))?;
    } else {
        let rgb = image.into_rgb8();
        JpegEncoder::new_with_quality(&mut bytes, JPEG_QUALITY)
            .encode(
                rgb.as_raw(),
                rgb.width(),
                rgb.height(),
                image::ExtendedColorType::Rgb8,
            )
            .map_err(|error| storage("image_preview_encode", &error.to_string()))?;
    }
    Ok(bytes)
}

fn has_transparency(image: &DynamicImage) -> bool {
    if !image.color().has_alpha() {
        return false;
    }
    if let Some(rgba) = image.as_rgba8() {
        return rgba.pixels().any(|pixel| pixel.0[3] < u8::MAX);
    }
    if let Some(luma_alpha) = image.as_luma_alpha8() {
        return luma_alpha.pixels().any(|pixel| pixel.0[1] < u8::MAX);
    }
    image.to_rgba8().pixels().any(|pixel| pixel.0[3] < u8::MAX)
}

fn input_error(error: &io::Error) -> LomoError {
    storage("image_preview_read", &error.to_string())
}

fn decode_error(error: &image::ImageError) -> LomoError {
    validation("image_preview_decode", &error.to_string())
}
