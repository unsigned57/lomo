#[cfg(test)]
#[expect(
    clippy::expect_used,
    reason = "fixture setup and decoding must succeed"
)]
mod tests {
    use std::io::Cursor;

    use image::{ExtendedColorType, ImageFormat, Rgba, RgbaImage, codecs::jpeg::JpegEncoder};

    #[test]
    fn a_rotated_original_produces_oriented_jpeg_tiers_and_a_content_hash() {
        for (width, height, grid, preview) in [
            (1200, 600, (160, 320), (512, 1024)),
            (1200, 1, (1, 320), (1, 1024)),
            (638, 159, (79, 320), (159, 638)),
            (849, 1277, (320, 212), (1024, 680)),
        ] {
            check_rotated_tiers(width, height, grid, preview);
        }
    }

    fn check_rotated_tiers(width: u32, height: u32, grid: (u32, u32), preview: (u32, u32)) {
        let mut jpeg = Vec::new();
        let pixels = vec![135; usize::try_from(width * height * 3).expect("fixture size")];
        JpegEncoder::new(&mut jpeg)
            .encode(&pixels, width, height, ExtendedColorType::Rgb8)
            .expect("encode JPEG");
        let exif = [
            0xff, 0xe1, 0, 34, b'E', b'x', b'i', b'f', 0, 0, b'I', b'I', 42, 0, 8, 0, 0, 0, 1, 0,
            0x12, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0,
        ];
        jpeg.splice(2..2, exif);

        for (tier, expected) in [
            (lomo_media::ImagePreviewTier::Grid, grid),
            (lomo_media::ImagePreviewTier::Preview, preview),
        ] {
            let result = lomo_media::derive_image_tier(Cursor::new(&jpeg), tier)
                .expect("derive requested tier");
            assert_eq!(
                (
                    result.metadata.width,
                    result.metadata.height,
                    result.metadata.orientation
                ),
                (height, width, 6)
            );
            assert_eq!(
                result.metadata.content_blake3,
                blake3::hash(&jpeg).to_hex().as_str()
            );
            assert_ne!(result.metadata.thumbhash, Vec::<u8>::new());
            assert_eq!(
                image::guess_format(&result.bytes).expect("guess JPEG format"),
                ImageFormat::Jpeg
            );
            let image = image::load_from_memory(&result.bytes).expect("decode derivative");
            assert_eq!(
                (image.width(), image.height()),
                expected,
                "{width}x{height} {tier:?}"
            );
        }
    }

    #[test]
    fn transparent_png_preserves_alpha_as_lossless_webp() {
        let mut rgba = RgbaImage::from_pixel(400, 200, Rgba([20, 120, 200, 255]));
        rgba.put_pixel(0, 0, Rgba([20, 120, 200, 0]));
        let mut png = Vec::new();
        image::DynamicImage::ImageRgba8(rgba)
            .write_to(&mut Cursor::new(&mut png), ImageFormat::Png)
            .expect("encode PNG");

        let derived =
            lomo_media::derive_image_tier(Cursor::new(&png), lomo_media::ImagePreviewTier::Grid)
                .expect("derive transparent grid");
        assert_eq!(
            image::guess_format(&derived.bytes).expect("guess WebP format"),
            ImageFormat::WebP
        );
        let decoded = image::load_from_memory(&derived.bytes).expect("decode WebP");
        assert_eq!((decoded.width(), decoded.height()), (320, 160));
        assert!(
            decoded
                .into_rgba8()
                .pixels()
                .any(|pixel| pixel.0[3] < u8::MAX)
        );
    }

    #[test]
    fn unrecognized_original_fails_without_creating_derivatives() {
        let error = lomo_media::derive_image_tier(
            Cursor::new(b"this is not an image"),
            lomo_media::ImagePreviewTier::Grid,
        )
        .expect_err("reject non-image");
        assert_eq!(error.code(), "image_preview_decode");
    }
}
