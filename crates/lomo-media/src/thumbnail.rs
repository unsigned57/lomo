use std::io::{self, BufRead, BufReader, Read, Seek, SeekFrom};

use exif::{DateTime, Error as ExifError, In, Reader, Tag, Value};
use fast_image_resize::{FilterType, ResizeAlg, ResizeOptions, Resizer};
use image::{
    DynamicImage, GrayImage, ImageDecoder, ImageEncoder, ImageFormat, ImageReader, Limits,
    RgbImage, codecs::webp::WebPEncoder, metadata::Orientation,
};
use jpeg_decoder::{CodingProcess, Decoder as JpegDecoder, PixelFormat};
use lomo_core::LomoError;

use crate::error::{storage, validation};

const GRID_SIZE: u32 = 320;
const PREVIEW_SIZE: u32 = 1_024;
const HASH_SIZE: u32 = 32;
const MAX_IMAGE_BYTES: u64 = 128 * 1024 * 1024;
const MAX_DECODE_BYTES: u64 = 192 * 1024 * 1024;
const MAX_DIMENSION: u32 = 32_768;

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

/// Both encoded display tiers derived from a single decode.
#[derive(Debug)]
pub struct ImageDerivatives {
    pub metadata: ImageMetadata,
    pub grid_webp: Vec<u8>,
    pub preview_webp: Vec<u8>,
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

/// Builds both thumbnail tiers from a seekable original, keeping original bytes off the FFI wire.
///
/// # Errors
/// Rejects unsupported, oversized, and corrupt images and surfaces input or encoding failures.
pub fn derive_image<R: Read + Seek>(mut source: R) -> Result<ImageDerivatives, LomoError> {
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
    } = decode_image(reader)?;
    let orientation = transform.to_exif();
    let (width, height) = if orientation >= 5 {
        (height, width)
    } else {
        (width, height)
    };
    let mut resizer = Resizer::new();
    let mut preview = {
        if pixels.width().max(pixels.height()) <= PREVIEW_SIZE {
            pixels
        } else {
            let reduced = shrink(&mut resizer, &pixels, PREVIEW_SIZE)?;
            drop(pixels);
            reduced
        }
    };
    let content_hash = source.finish().map_err(|error| input_error(&error))?;
    resizer.reset_internal_buffers();
    preview.apply_orientation(transform);
    let grid = shrink(&mut resizer, &preview, GRID_SIZE)?;
    let hash = shrink(&mut resizer, &grid, HASH_SIZE)?.into_rgba8();
    let thumbhash =
        thumbhash::rgba_to_thumb_hash(hash.width() as usize, hash.height() as usize, hash.as_raw());
    Ok(ImageDerivatives {
        metadata: ImageMetadata {
            content_blake3: content_hash.to_hex().to_string(),
            size_bytes,
            width,
            height,
            orientation,
            thumbhash,
        },
        grid_webp: webp(grid)?,
        preview_webp: webp(preview)?,
    })
}

struct DecodedImage {
    width: u32,
    height: u32,
    transform: Orientation,
    pixels: DynamicImage,
}

fn decode_image<R: BufRead + Seek>(mut reader: ImageReader<R>) -> Result<DecodedImage, LomoError> {
    if reader.format() == Some(ImageFormat::Jpeg) {
        let mut input = reader.into_inner();
        if let Some(decoded) = decode_reduced_jpeg(&mut input)? {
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

fn decode_reduced_jpeg(source: impl Read) -> Result<Option<DecodedImage>, LomoError> {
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
    if longest <= PREVIEW_SIZE
        || info.coding_process != CodingProcess::DctSequential
        || !matches!(info.pixel_format, PixelFormat::RGB24 | PixelFormat::L8)
    {
        return Ok(None);
    }
    let reduced_target = |axis: u32| -> Result<u16, LomoError> {
        u16::try_from((axis * PREVIEW_SIZE / longest).max(1))
            .map_err(|error| validation("image_preview_decode_size", &error.to_string()))
    };
    let (scaled_width, scaled_height) = decoder
        .scale(reduced_target(width)?, reduced_target(height)?)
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

fn shrink(
    resizer: &mut Resizer,
    image: &DynamicImage,
    limit: u32,
) -> Result<DynamicImage, LomoError> {
    let longest = image.width().max(image.height());
    if longest <= limit {
        return Ok(image.clone());
    }
    let width = (image.width() * limit / longest).max(1);
    let height = (image.height() * limit / longest).max(1);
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

fn webp(image: DynamicImage) -> Result<Vec<u8>, LomoError> {
    let image = image.into_rgba8();
    let mut bytes = Vec::new();
    WebPEncoder::new_lossless(&mut bytes)
        .write_image(
            image.as_raw(),
            image.width(),
            image.height(),
            image::ExtendedColorType::Rgba8,
        )
        .map_err(|error| storage("image_preview_encode", &error.to_string()))?;
    Ok(bytes)
}

fn input_error(error: &io::Error) -> LomoError {
    storage("image_preview_read", &error.to_string())
}

fn decode_error(error: &image::ImageError) -> LomoError {
    validation("image_preview_decode", &error.to_string())
}
